/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;
import org.whispersystems.textsecuregcm.util.ResilienceUtil;
import org.whispersystems.textsecuregcm.util.Util;

/**
 * A sliding window rate limiter implementation that provides more accurate rate limiting
 * compared to token bucket algorithms. Uses Redis sorted sets to track request timestamps
 * within a sliding time window.
 */
public class SlidingWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<RateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;
  private final Counter limitExceededCounter;
  private final Counter requestCounter;

  private static final String RETRY_NAME = ResilienceUtil.name(SlidingWindowRateLimiter.class);

  public SlidingWindowRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.configResolver = requireNonNull(configResolver);
    this.validateScript = requireNonNull(validateScript);
    this.cluster = requireNonNull(cluster);
    this.retryExecutor = requireNonNull(retryExecutor);
    this.clock = requireNonNull(clock);
    this.limitExceededCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "exceeded"), "rateLimiterName", name);
    this.requestCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "requests"), "rateLimiterName", name);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    requestCounter.increment();
    final RateLimiterConfig config = config();
    
    try {
      final long currentRequests = executeValidateScript(config, key, amount, true);
      if (currentRequests > config.bucketSize()) {
        limitExceededCounter.increment();
        final Duration retryAfter = calculateRetryAfter(config, currentRequests);
        throw new RateLimitExceededException(retryAfter);
      }
    } catch (final Exception e) {
      if (e instanceof RateLimitExceededException rateLimitExceededException) {
        throw rateLimitExceededException;
      }

      if (!config.failOpen()) {
        throw e;
      }
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    requestCounter.increment();
    final RateLimiterConfig config = config();

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(currentRequests -> {
          if (currentRequests <= config.bucketSize()) {
            return CompletableFuture.completedFuture((Void) null);
          }
          limitExceededCounter.increment();
          final Duration retryAfter = calculateRetryAfter(config, currentRequests);
          return CompletableFuture.failedFuture(new RateLimitExceededException(retryAfter));
        })
        .exceptionally(throwable -> {
          if (ExceptionUtils.unwrap(throwable) instanceof RateLimitExceededException rateLimitExceededException) {
            throw ExceptionUtils.wrap(rateLimitExceededException);
          }

          if (config.failOpen()) {
            return null;
          }

          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final RateLimiterConfig config = config();
    try {
      final long currentRequests = executeValidateScript(config, key, permits, false);
      return currentRequests + permits <= config.bucketSize();
    } catch (final Exception e) {
      if (config.failOpen()) {
        return true;
      } else {
        throw e;
      }
    }
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final RateLimiterConfig config = config();
    return executeValidateScriptAsync(config, key, amount, false)
        .thenApply(currentRequests -> currentRequests + amount <= config.bucketSize())
        .exceptionally(throwable -> {
          if (config.failOpen()) {
            return true;
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public void clear(final String key) {
    ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeRunnable(() -> cluster.useCluster(connection -> 
            connection.sync().del(slidingWindowKey(name, key))));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> 
            cluster.withCluster(connection -> 
                connection.async().del(slidingWindowKey(name, key)))
            .thenRun(Util.NOOP));
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get();
  }

  private long executeValidateScript(final RateLimiterConfig config, final String key, 
                                   final int amount, final boolean applyChanges) {
    final List<String> keys = List.of(slidingWindowKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),
        String.valueOf(config.permitRegenerationDuration().toMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(final RateLimiterConfig config, 
                                                         final String key, final int amount, 
                                                         final boolean applyChanges) {
    final List<String> keys = List.of(slidingWindowKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),
        String.valueOf(config.permitRegenerationDuration().toMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final RateLimiterConfig config, final long currentRequests) {
    // Calculate how long to wait for the sliding window to allow new requests
    final long excessRequests = currentRequests - config.bucketSize();
    final long windowSizeMillis = config.permitRegenerationDuration().toMillis();
    
    // Estimate retry time based on when oldest requests in the window will expire
    return Duration.ofMillis(Math.min(windowSizeMillis, 
        (excessRequests * windowSizeMillis) / config.bucketSize()));
  }

  private static String slidingWindowKey(final String name, final String key) {
    return "sliding_window::" + name + "::" + key;
  }
}