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
 * A fixed window rate limiter implementation that resets counters at fixed intervals.
 * This is the most memory-efficient algorithm but allows bursts at window boundaries.
 */
public class FixedWindowRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<EnhancedRateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Counter limitExceededCounter;
  private final Clock clock;

  private static final String RETRY_NAME = ResilienceUtil.name(FixedWindowRateLimiter.class);

  public FixedWindowRateLimiter(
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
        "algorithm", "FIXED_WINDOW"
    );
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.FIXED_WINDOW) {
      throw new IllegalStateException("FixedWindowRateLimiter requires FIXED_WINDOW algorithm");
    }

    try {
      final long deficitAmount = executeValidateScript(config, key, amount, true);
      if (deficitAmount > 0) {
        limitExceededCounter.increment();
        
        // Calculate retry after based on window size
        final Duration windowSize = config.windowSize().orElse(config.permitRegenerationDuration());
        final Duration retryAfter = calculateRetryAfter(windowSize);
        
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
    
    if (config.algorithm() != RateLimitAlgorithm.FIXED_WINDOW) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("FixedWindowRateLimiter requires FIXED_WINDOW algorithm"));
    }

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(deficitAmount -> {
          if (deficitAmount == 0) {
            return CompletableFuture.completedFuture((Void) null);
          }
          
          limitExceededCounter.increment();
          
          final Duration windowSize = config.windowSize().orElse(config.permitRegenerationDuration());
          final Duration retryAfter = calculateRetryAfter(windowSize);
          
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
    
    if (config.algorithm() != RateLimitAlgorithm.FIXED_WINDOW) {
      throw new IllegalStateException("FixedWindowRateLimiter requires FIXED_WINDOW algorithm");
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
    
    if (config.algorithm() != RateLimitAlgorithm.FIXED_WINDOW) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("FixedWindowRateLimiter requires FIXED_WINDOW algorithm"));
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
    // For fixed window, we need to clear all possible window keys
    // This is a simplified implementation - in practice, we'd need to track active windows
    ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeRunnable(() -> cluster.useCluster(connection -> {
          final String pattern = bucketName(name, key) + ":window:*";
          // Note: In production, you'd want to use SCAN instead of KEYS for better performance
          final List<String> keys = connection.sync().keys(pattern);
          if (!keys.isEmpty()) {
            connection.sync().del(keys.toArray(new String[0]));
          }
        }));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> 
            cluster.withCluster(connection -> {
              final String pattern = bucketName(name, key) + ":window:*";
              return connection.async().keys(pattern)
                  .thenCompose(keys -> {
                    if (keys.isEmpty()) {
                      return CompletableFuture.completedFuture(0L);
                    }
                    return connection.async().del(keys.toArray(new String[0]));
                  })
                  .thenRun(Util.NOOP);
            }));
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
    
    final Duration windowSize = config.windowSize().orElse(config.permitRegenerationDuration());
    
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        "FIXED_WINDOW",                                // ARGV[1] - algorithm
        String.valueOf(config.bucketSize()),           // ARGV[2] - max requests
        String.valueOf(windowSize.toMillis()),         // ARGV[3] - window size in ms
        String.valueOf(clock.millis()),                // ARGV[4] - current timestamp
        String.valueOf(amount),                        // ARGV[5] - requested amount
        String.valueOf(applyChanges),                  // ARGV[6] - whether to consume
        "{}"                                           // ARGV[7] - additional config (empty for fixed window)
    );
    
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    
    final Duration windowSize = config.windowSize().orElse(config.permitRegenerationDuration());
    
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        "FIXED_WINDOW",                                // ARGV[1] - algorithm
        String.valueOf(config.bucketSize()),           // ARGV[2] - max requests
        String.valueOf(windowSize.toMillis()),         // ARGV[3] - window size in ms
        String.valueOf(clock.millis()),                // ARGV[4] - current timestamp
        String.valueOf(amount),                        // ARGV[5] - requested amount
        String.valueOf(applyChanges),                  // ARGV[6] - whether to consume
        "{}"                                           // ARGV[7] - additional config (empty for fixed window)
    );
    
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Duration calculateRetryAfter(final Duration windowSize) {
    // For fixed window, calculate time until next window
    final long currentTimeMs = clock.millis();
    final long windowSizeMs = windowSize.toMillis();
    final long currentWindow = currentTimeMs / windowSizeMs;
    final long nextWindowStart = (currentWindow + 1) * windowSizeMs;
    final long retryAfterMs = nextWindowStart - currentTimeMs;
    
    return Duration.ofMillis(Math.max(1000, retryAfterMs)); // Minimum 1 second retry
  }

  private static String bucketName(final String name, final String key) {
    return "fixed_window::" + name + "::" + key;
  }
}