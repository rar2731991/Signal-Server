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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;
import org.whispersystems.textsecuregcm.util.Util;

/**
 * Sliding window rate limiter implementation using Redis.
 * Maintains a rolling window of requests and provides smooth rate limiting.
 */
public class SlidingWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<EnhancedRateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Counter limitExceededCounter;
  private final Counter requestCounter;
  private final Clock clock;

  public SlidingWindowRateLimiter(
      final String name,
      final Supplier<EnhancedRateLimiterConfig> configResolver,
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
        MetricsUtil.name(getClass(), "exceeded"), 
        "rateLimiterName", name,
        "algorithm", "sliding_window"
    );
    this.requestCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "requests"),
        "rateLimiterName", name,
        "algorithm", "sliding_window"
    );
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final EnhancedRateLimiterConfig config = config();
    requestCounter.increment();
    
    try {
      final long rejectedAmount = executeValidateScript(config, key, amount, true);
      if (rejectedAmount > 0) {
        limitExceededCounter.increment();
        final Duration retryAfter = calculateRetryAfter(config, rejectedAmount);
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
    final EnhancedRateLimiterConfig config = config();
    requestCounter.increment();

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(rejectedAmount -> {
          if (rejectedAmount == 0) {
            return CompletableFuture.completedFuture((Void) null);
          }
          limitExceededCounter.increment();
          final Duration retryAfter = calculateRetryAfter(config, rejectedAmount);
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
    final EnhancedRateLimiterConfig config = config();
    try {
      final long rejectedAmount = executeValidateScript(config, key, permits, false);
      return rejectedAmount == 0;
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
    final EnhancedRateLimiterConfig config = config();
    return executeValidateScriptAsync(config, key, amount, false)
        .thenApply(rejectedAmount -> rejectedAmount == 0)
        .exceptionally(throwable -> {
          if (config.failOpen()) {
            return true;
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public void clear(final String key) {
    cluster.useCluster(connection -> connection.sync().del(bucketName(name, key)));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return cluster.withCluster(connection -> connection.async().del(bucketName(name, key)))
        .thenRun(Util.NOOP);
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get().toLegacyConfig();
  }

  public EnhancedRateLimiterConfig enhancedConfig() {
    return configResolver.get();
  }

  private long executeValidateScript(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),
        String.valueOf(config.windowSize().orElse(Duration.ofMinutes(1)).toMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),
        String.valueOf(config.windowSize().orElse(Duration.ofMinutes(1)).toMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges)
    );
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final EnhancedRateLimiterConfig config, final long rejectedAmount) {
    // For sliding window, calculate retry time based on when the window will have enough space
    final long windowSizeMs = config.windowSize().orElse(Duration.ofMinutes(1)).toMillis();
    final double requestsPerMs = (double) config.bucketSize() / windowSizeMs;
    final long retryAfterMs = (long) Math.ceil(rejectedAmount / requestsPerMs);
    return Duration.ofMillis(Math.min(retryAfterMs, windowSizeMs));
  }

  private static String bucketName(final String name, final String key) {
    return "sliding_window::" + name + "::" + key;
  }
}