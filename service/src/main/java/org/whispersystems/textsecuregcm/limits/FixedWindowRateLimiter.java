/*
 * Copyright 2025 Signal Messenger, LLC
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
 * A fixed window rate limiter implementation using Redis counters.
 * This provides simple and efficient rate limiting by dividing time into
 * fixed windows and counting requests within each window.
 */
public class FixedWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<RateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Counter limitExceededCounter;
  private final Clock clock;

  private static final String RETRY_NAME = ResilienceUtil.name(FixedWindowRateLimiter.class);

  public FixedWindowRateLimiter(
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
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final RateLimiterConfig config = config();
    try {
      final long deficitAmount = executeValidateScript(config, key, amount, true);
      if (deficitAmount > 0) {
        limitExceededCounter.increment();
        // For fixed window, calculate retry after based on when the current window ends
        final Duration retryAfter = calculateRetryAfter(config);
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
    final RateLimiterConfig config = config();

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(deficitAmount -> {
          if (deficitAmount == 0) {
            return CompletableFuture.completedFuture((Void) null);
          }
          limitExceededCounter.increment();
          final Duration retryAfter = calculateRetryAfter(config);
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
      final long deficitAmount = executeValidateScript(config, key, permits, false);
      return deficitAmount == 0;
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
        .thenApply(deficitAmount -> deficitAmount == 0)
        .exceptionally(throwable -> {
          if (config.failOpen()) {
            return true;
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public void clear(final String key) {
    final RateLimiterConfig config = config();
    final long currentTimeMs = clock.millis();
    final long windowSizeMs = config.permitRegenerationDuration().toMillis();
    final long windowStart = (currentTimeMs / windowSizeMs) * windowSizeMs;
    final String windowKey = fixedWindowKey(name, key) + ":" + windowStart;
    
    ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeRunnable(() -> cluster.useCluster(connection -> connection.sync().del(windowKey)));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    final RateLimiterConfig config = config();
    final long currentTimeMs = clock.millis();
    final long windowSizeMs = config.permitRegenerationDuration().toMillis();
    final long windowStart = (currentTimeMs / windowSizeMs) * windowSizeMs;
    final String windowKey = fixedWindowKey(name, key) + ":" + windowStart;
    
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> cluster.withCluster(connection -> 
            connection.async().del(windowKey)).thenRun(Util.NOOP));
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get();
  }

  private long executeValidateScript(final RateLimiterConfig config, final String key, final int amount, final boolean applyChanges) {
    final List<String> keys = List.of(fixedWindowKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.permitRegenerationDuration().toMillis()),
        String.valueOf(config.bucketSize()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(final RateLimiterConfig config, final String key, final int amount, final boolean applyChanges) {
    final List<String> keys = List.of(fixedWindowKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.permitRegenerationDuration().toMillis()),
        String.valueOf(config.bucketSize()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final RateLimiterConfig config) {
    // For fixed window, calculate time until the current window ends
    final long currentTimeMs = clock.millis();
    final long windowSizeMs = config.permitRegenerationDuration().toMillis();
    final long windowStart = (currentTimeMs / windowSizeMs) * windowSizeMs;
    final long windowEnd = windowStart + windowSizeMs;
    final long retryAfterMs = Math.max(1000, windowEnd - currentTimeMs);
    return Duration.ofMillis(retryAfterMs);
  }

  private static String fixedWindowKey(final String name, final String key) {
    return "fixed_window::" + name + "::" + key;
  }
}