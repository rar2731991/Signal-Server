/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * Factory for creating enhanced rate limiters with different algorithms and capabilities.
 * Provides a centralized way to create and configure various types of rate limiters.
 */
public class EnhancedRateLimiterFactory {

  private final FaultTolerantRedisClusterClient redisCluster;
  private final ScheduledExecutorService executorService;
  private final Clock clock;
  
  // Lua scripts for different algorithms
  private final ClusterLuaScript tokenBucketScript;
  private final ClusterLuaScript slidingWindowScript;

  public EnhancedRateLimiterFactory(
      final FaultTolerantRedisClusterClient redisCluster,
      final ScheduledExecutorService executorService,
      final Clock clock) {
    this.redisCluster = requireNonNull(redisCluster);
    this.executorService = requireNonNull(executorService);
    this.clock = requireNonNull(clock);
    
    try {
      this.tokenBucketScript = ClusterLuaScript.fromResource(
          redisCluster, "lua/validate_rate_limit.lua", ScriptOutputType.INTEGER);
      this.slidingWindowScript = ClusterLuaScript.fromResource(
          redisCluster, "lua/validate_sliding_window_rate_limit.lua", ScriptOutputType.INTEGER);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load rate limiting Lua scripts", e);
    }
  }

  /**
   * Creates a standard token bucket rate limiter (existing implementation).
   */
  public RateLimiter createTokenBucketRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver) {
    return new DynamicRateLimiter(
        name,
        configResolver,
        tokenBucketScript,
        redisCluster,
        executorService,
        clock
    );
  }

  /**
   * Creates a sliding window rate limiter for more accurate burst control.
   */
  public RateLimiter createSlidingWindowRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver) {
    return new SlidingWindowRateLimiter(
        name,
        configResolver,
        slidingWindowScript,
        redisCluster,
        executorService,
        clock
    );
  }

  /**
   * Creates an adaptive rate limiter that adjusts based on system performance.
   */
  public RateLimiter createAdaptiveRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> baseConfigResolver) {
    return new AdaptiveRateLimiter(
        name,
        baseConfigResolver,
        tokenBucketScript,
        redisCluster,
        executorService,
        clock
    );
  }

  /**
   * Creates a hierarchical rate limiter with multiple enforcement levels.
   */
  public HierarchicalRateLimiter.Builder createHierarchicalRateLimiter(final String name) {
    return new HierarchicalRateLimiter.Builder(name);
  }

  /**
   * Creates a rate limiter with enhanced metrics collection.
   */
  public RateLimiter createMetricsEnhancedRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver,
      final RateLimiterType type) {
    
    final RateLimiter baseRateLimiter = switch (type) {
      case TOKEN_BUCKET -> createTokenBucketRateLimiter(name, configResolver);
      case SLIDING_WINDOW -> createSlidingWindowRateLimiter(name, configResolver);
      case ADAPTIVE -> createAdaptiveRateLimiter(name, configResolver);
    };
    
    return new MetricsEnhancedRateLimiter(name, baseRateLimiter);
  }

  /**
   * Creates a comprehensive rate limiter with account, IP, and global levels.
   */
  public RateLimiter createComprehensiveRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> accountConfigResolver,
      final Supplier<RateLimiterConfig> ipConfigResolver,
      final Supplier<RateLimiterConfig> globalConfigResolver,
      final Function<String, String> ipExtractor) {
    
    final RateLimiter accountLimiter = createAdaptiveRateLimiter(
        name + "_account", accountConfigResolver);
    final RateLimiter ipLimiter = createSlidingWindowRateLimiter(
        name + "_ip", ipConfigResolver);
    final RateLimiter globalLimiter = createTokenBucketRateLimiter(
        name + "_global", globalConfigResolver);
    
    return createHierarchicalRateLimiter(name)
        .addAccountLevel(accountLimiter)
        .addIpLevel(ipLimiter, ipExtractor)
        .addGlobalLevel(globalLimiter)
        .build();
  }

  /**
   * Creates a rate limiter optimized for high-throughput scenarios.
   */
  public RateLimiter createHighThroughputRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver) {
    // Use sliding window for accuracy with adaptive capabilities
    final RateLimiter slidingWindow = createSlidingWindowRateLimiter(name, configResolver);
    return new AdaptiveRateLimiter(
        name + "_adaptive",
        configResolver,
        slidingWindowScript,
        redisCluster,
        executorService,
        clock
    );
  }

  /**
   * Creates a rate limiter optimized for security-sensitive operations.
   */
  public RateLimiter createSecurityRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver) {
    // Use strict sliding window without adaptive behavior
    return createMetricsEnhancedRateLimiter(name, configResolver, RateLimiterType.SLIDING_WINDOW);
  }

  /**
   * Enum for different rate limiter types.
   */
  public enum RateLimiterType {
    TOKEN_BUCKET,
    SLIDING_WINDOW,
    ADAPTIVE
  }

  /**
   * A rate limiter wrapper that adds enhanced metrics collection.
   */
  private static class MetricsEnhancedRateLimiter implements RateLimiter {
    private final RateLimiter delegate;
    private final RateLimitMetrics metrics;

    public MetricsEnhancedRateLimiter(final String name, final RateLimiter delegate) {
      this.delegate = requireNonNull(delegate);
      this.metrics = new RateLimitMetrics(name);
    }

    @Override
    public void validate(final String key, final int amount) throws RateLimitExceededException {
      final long startTime = System.nanoTime();
      try {
        delegate.validate(key, amount);
        final long duration = System.nanoTime() - startTime;
        metrics.recordAllowedRequest(java.time.Duration.ofNanos(duration));
      } catch (final RateLimitExceededException e) {
        final long duration = System.nanoTime() - startTime;
        metrics.recordDeniedRequest(key, java.time.Duration.ofNanos(duration), 
            e.getRetryDuration().orElse(null));
        throw e;
      }
    }

    @Override
    public java.util.concurrent.CompletionStage<Void> validateAsync(final String key, final int amount) {
      final long startTime = System.nanoTime();
      return delegate.validateAsync(key, amount)
          .whenComplete((result, throwable) -> {
            final long duration = System.nanoTime() - startTime;
            if (throwable == null) {
              metrics.recordAllowedRequest(java.time.Duration.ofNanos(duration));
            } else if (throwable instanceof RateLimitExceededException rateLimitException) {
              metrics.recordDeniedRequest(key, java.time.Duration.ofNanos(duration),
                  rateLimitException.getRetryDuration().orElse(null));
            }
          });
    }

    @Override
    public boolean hasAvailablePermits(final String key, final int permits) {
      return delegate.hasAvailablePermits(key, permits);
    }

    @Override
    public java.util.concurrent.CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
      return delegate.hasAvailablePermitsAsync(key, amount);
    }

    @Override
    public void clear(final String key) {
      delegate.clear(key);
    }

    @Override
    public java.util.concurrent.CompletionStage<Void> clearAsync(final String key) {
      return delegate.clearAsync(key);
    }

    @Override
    public RateLimiterConfig config() {
      return delegate.config();
    }

    public RateLimitMetrics getMetrics() {
      return metrics;
    }
  }
}