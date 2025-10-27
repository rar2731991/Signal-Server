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
 * A sliding window rate limiter implementation using Redis sorted sets.
 * This provides better burst handling and more accurate rate limiting
 * compared to the token bucket approach.
 */
public class SlidingWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<SlidingWindowRateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Counter limitExceededCounter;
  private final Clock clock;

  private static final String RETRY_NAME = ResilienceUtil.name(SlidingWindowRateLimiter.class);

  public SlidingWindowRateLimiter(
      final String name,
      final Supplier<SlidingWindowRateLimiterConfig> configResolver,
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
    final SlidingWindowRateLimiterConfig config = configResolver.get();
    try {
      final long currentCount = executeValidateScript(config, key, amount, true);
      if (currentCount > config.maxRequests()) {
        limitExceededCounter.increment();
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
    final SlidingWindowRateLimiterConfig config = configResolver.get();

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(currentCount -> {
          if (currentCount <= config.maxRequests()) {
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
    final SlidingWindowRateLimiterConfig config = configResolver.get();
    try {
      final long currentCount = executeValidateScript(config, key, permits, false);
      return currentCount + permits <= config.maxRequests();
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
    final SlidingWindowRateLimiterConfig config = configResolver.get();
    return executeValidateScriptAsync(config, key, amount, false)
        .thenApply(currentCount -> currentCount + amount <= config.maxRequests())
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
    final SlidingWindowRateLimiterConfig swConfig = configResolver.get();
    // Convert to standard RateLimiterConfig for compatibility
    return new RateLimiterConfig(
        swConfig.maxRequests(),
        swConfig.windowDuration().dividedBy(swConfig.maxRequests()),
        swConfig.failOpen()
    );
  }

  private long executeValidateScript(
      final SlidingWindowRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    final List<String> keys = List.of(slidingWindowKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.maxRequests()),
        String.valueOf(config.windowDuration().toMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(
      final SlidingWindowRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    final List<String> keys = List.of(slidingWindowKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.maxRequests()),
        String.valueOf(config.windowDuration().toMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final SlidingWindowRateLimiterConfig config) {
    // For sliding window, retry after a portion of the window duration
    return config.windowDuration().dividedBy(4);
  }

  private static String slidingWindowKey(final String name, final String key) {
    return "sliding_window::" + name + "::" + key;
  }
}