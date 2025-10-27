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
 * A sliding window rate limiter implementation that maintains precise rate limiting
 * over a sliding time window. This provides more accurate rate limiting compared to
 * token bucket algorithms but uses more memory.
 */
public class SlidingWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<EnhancedRateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Counter limitExceededCounter;
  private final Clock clock;

  private static final String RETRY_NAME = ResilienceUtil.name(SlidingWindowRateLimiter.class);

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
        "algorithm", "SLIDING_WINDOW"
    );
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.SLIDING_WINDOW) {
      throw new IllegalStateException("SlidingWindowRateLimiter requires SLIDING_WINDOW algorithm");
    }

    try {
      final long deficitAmount = executeValidateScript(config, key, amount, true);
      if (deficitAmount > 0) {
        limitExceededCounter.increment();
        
        // Calculate retry after based on window size and current usage
        final Duration windowSize = config.windowSize().orElseThrow(
            () -> new IllegalStateException("Window size must be configured for sliding window algorithm"));
        final Duration retryAfter = calculateRetryAfter(windowSize, deficitAmount, config.bucketSize());
        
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
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.SLIDING_WINDOW) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("SlidingWindowRateLimiter requires SLIDING_WINDOW algorithm"));
    }

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(deficitAmount -> {
          if (deficitAmount == 0) {
            return CompletableFuture.completedFuture((Void) null);
          }
          
          limitExceededCounter.increment();
          
          final Duration windowSize = config.windowSize().orElseThrow(
              () -> new IllegalStateException("Window size must be configured for sliding window algorithm"));
          final Duration retryAfter = calculateRetryAfter(windowSize, deficitAmount, config.bucketSize());
          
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
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.SLIDING_WINDOW) {
      throw new IllegalStateException("SlidingWindowRateLimiter requires SLIDING_WINDOW algorithm");
    }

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
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.SLIDING_WINDOW) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("SlidingWindowRateLimiter requires SLIDING_WINDOW algorithm"));
    }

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
    ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeRunnable(() -> cluster.useCluster(connection -> connection.sync().del(bucketName(name, key))));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> 
            cluster.withCluster(connection -> connection.async().del(bucketName(name, key)))
                .thenRun(Util.NOOP));
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get().toLegacyConfig();
  }

  /**
   * Gets the enhanced configuration for this rate limiter.
   */
  public EnhancedRateLimiterConfig enhancedConfig() {
    return configResolver.get();
  }

  private long executeValidateScript(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    
    final Duration windowSize = config.windowSize().orElseThrow(
        () -> new IllegalStateException("Window size must be configured for sliding window algorithm"));
    final int windowPrecision = config.windowPrecision().orElse(10);
    
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),           // ARGV[1] - max requests
        String.valueOf(windowSize.toMillis()),         // ARGV[2] - window size in ms
        String.valueOf(clock.millis()),                // ARGV[3] - current timestamp
        String.valueOf(amount),                        // ARGV[4] - requested amount
        String.valueOf(applyChanges),                  // ARGV[5] - whether to consume
        String.valueOf(windowPrecision)                // ARGV[6] - window precision
    );
    
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    
    final Duration windowSize = config.windowSize().orElseThrow(
        () -> new IllegalStateException("Window size must be configured for sliding window algorithm"));
    final int windowPrecision = config.windowPrecision().orElse(10);
    
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),           // ARGV[1] - max requests
        String.valueOf(windowSize.toMillis()),         // ARGV[2] - window size in ms
        String.valueOf(clock.millis()),                // ARGV[3] - current timestamp
        String.valueOf(amount),                        // ARGV[4] - requested amount
        String.valueOf(applyChanges),                  // ARGV[5] - whether to consume
        String.valueOf(windowPrecision)                // ARGV[6] - window precision
    );
    
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final Duration windowSize, final long deficitAmount, final int maxRequests) {
    // For sliding window, the retry time is based on when the oldest requests in the window will expire
    // This is an approximation - in practice, requests are distributed throughout the window
    final double utilizationRatio = (double) deficitAmount / maxRequests;
    final long retryAfterMs = Math.min(
        windowSize.toMillis(),
        (long) (windowSize.toMillis() * utilizationRatio)
    );
    return Duration.ofMillis(Math.max(1000, retryAfterMs)); // Minimum 1 second retry
  }

  private static String bucketName(final String name, final String key) {
    return "sliding_window::" + name + "::" + key;
  }
}