/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;
import org.whispersystems.textsecuregcm.util.ResilienceUtil;
import org.whispersystems.textsecuregcm.util.Util;

/**
 * Sliding window rate limiter implementation.
 * Uses Redis sorted sets to track requests within a sliding time window.
 * Provides more accurate rate limiting compared to token bucket for scenarios
 * where precise request counting within a time window is required.
 */
public class SlidingWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<SlidingWindowRateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;
  private final RateLimitingMetrics.RateLimiterMetrics metrics;

  private static final String RETRY_NAME = ResilienceUtil.name(SlidingWindowRateLimiter.class);

  public SlidingWindowRateLimiter(
      final String name,
      final Supplier<SlidingWindowRateLimiterConfig> configResolver,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock,
      final RateLimitingMetrics rateLimitingMetrics) {
    this.name = requireNonNull(name);
    this.configResolver = requireNonNull(configResolver);
    this.validateScript = requireNonNull(validateScript);
    this.cluster = requireNonNull(cluster);
    this.retryExecutor = requireNonNull(retryExecutor);
    this.clock = requireNonNull(clock);
    this.metrics = rateLimitingMetrics.forRateLimiter(name);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final SlidingWindowRateLimiterConfig config = config();
    final Timer.Sample sample = metrics.startValidationTimer();
    
    try {
      metrics.recordValidationRequest(amount);
      
      final long deficitAmount = executeValidateScript(config, key, amount, true);
      if (deficitAmount > 0) {
        final Duration retryAfter = calculateRetryAfter(config, deficitAmount);
        metrics.recordValidationFailure((int) deficitAmount, retryAfter);
        throw new RateLimitExceededException(retryAfter);
      }
    } catch (final Exception e) {
      if (e instanceof RateLimitExceededException rateLimitExceededException) {
        throw rateLimitExceededException;
      }

      metrics.recordRedisFailure(e);
      if (!config.failOpen()) {
        throw e;
      } else {
        metrics.recordFailOpenActivation();
      }
    } finally {
      sample.stop();
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    final SlidingWindowRateLimiterConfig config = config();
    final Timer.Sample sample = metrics.startValidationTimer();

    metrics.recordValidationRequest(amount);

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(deficitAmount -> {
          sample.stop();
          if (deficitAmount == 0) {
            return CompletableFuture.completedFuture((Void) null);
          }
          
          final Duration retryAfter = calculateRetryAfter(config, deficitAmount);
          metrics.recordValidationFailure(deficitAmount.intValue(), retryAfter);
          return CompletableFuture.failedFuture(new RateLimitExceededException(retryAfter));
        })
        .exceptionally(throwable -> {
          sample.stop();
          if (ExceptionUtils.unwrap(throwable) instanceof RateLimitExceededException rateLimitExceededException) {
            throw ExceptionUtils.wrap(rateLimitExceededException);
          }

          metrics.recordRedisFailure(throwable);
          if (config.failOpen()) {
            metrics.recordFailOpenActivation();
            return null;
          }

          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final SlidingWindowRateLimiterConfig config = config();
    try {
      final long deficitAmount = executeValidateScript(config, key, permits, false);
      return deficitAmount == 0;
    } catch (final Exception e) {
      metrics.recordRedisFailure(e);
      if (config.failOpen()) {
        metrics.recordFailOpenActivation();
        return true;
      } else {
        throw e;
      }
    }
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final SlidingWindowRateLimiterConfig config = config();
    return executeValidateScriptAsync(config, key, amount, false)
        .thenApply(deficitAmount -> deficitAmount == 0)
        .exceptionally(throwable -> {
          metrics.recordRedisFailure(throwable);
          if (config.failOpen()) {
            metrics.recordFailOpenActivation();
            return true;
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public void clear(final String key) {
    ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeRunnable(() -> cluster.useCluster(connection -> connection.sync().del(bucketName(name, key))));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> cluster.withCluster(connection -> connection.async().del(bucketName(name, key)))
            .thenRun(Util.NOOP));
  }

  @Override
  public RateLimiterConfig config() {
    // Convert SlidingWindowRateLimiterConfig to RateLimiterConfig for interface compatibility
    final SlidingWindowRateLimiterConfig swConfig = configResolver.get();
    return new RateLimiterConfig(
        swConfig.maxRequests(),
        swConfig.windowDuration().dividedBy(swConfig.maxRequests()), // Approximate permit regeneration
        swConfig.failOpen()
    );
  }

  public SlidingWindowRateLimiterConfig slidingWindowConfig() {
    return configResolver.get();
  }

  private long executeValidateScript(final SlidingWindowRateLimiterConfig config, final String key, final int amount, final boolean applyChanges) {
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.windowDuration().toMillis()),
        String.valueOf(config.maxRequests()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(final SlidingWindowRateLimiterConfig config, final String key, final int amount, final boolean applyChanges) {
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.windowDuration().toMillis()),
        String.valueOf(config.maxRequests()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final SlidingWindowRateLimiterConfig config, final long deficitAmount) {
    // For sliding window, retry after is typically the remaining window duration
    // divided by the deficit to spread out the retry attempts
    final long retryAfterMs = Math.max(1000, config.windowDuration().toMillis() / Math.max(1, deficitAmount));
    return Duration.ofMillis(retryAfterMs);
  }

  private static String bucketName(final String name, final String key) {
    return "sliding_window::" + name + "::" + key;
  }
}