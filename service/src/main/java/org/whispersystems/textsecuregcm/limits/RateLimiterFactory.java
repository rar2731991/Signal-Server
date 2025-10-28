/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * Factory for creating rate limiters based on configuration.
 */
public class RateLimiterFactory {

  private final FaultTolerantRedisClusterClient cacheCluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;

  // Cached Lua scripts
  private final ClusterLuaScript tokenBucketScript;
  private final ClusterLuaScript slidingWindowScript;
  private final ClusterLuaScript fixedWindowScript;

  public RateLimiterFactory(
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock) {
    this.cacheCluster = cacheCluster;
    this.retryExecutor = retryExecutor;
    this.clock = clock;

    // Load Lua scripts
    try {
      this.tokenBucketScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/validate_rate_limit.lua", ScriptOutputType.INTEGER);
      this.slidingWindowScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/validate_sliding_window_rate_limit.lua", ScriptOutputType.INTEGER);
      this.fixedWindowScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/validate_fixed_window_rate_limit.lua", ScriptOutputType.INTEGER);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load rate limit validation scripts", e);
    }
  }

  /**
   * Create a rate limiter based on the enhanced configuration.
   */
  public RateLimiter createRateLimiter(
      final String name,
      final Supplier<EnhancedRateLimiterConfig> configResolver) {
    
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    return switch (config.type()) {
      case TOKEN_BUCKET -> new DynamicRateLimiter(
          name,
          () -> config.toLegacyConfig(),
          tokenBucketScript,
          cacheCluster,
          retryExecutor,
          clock
      );
      
      case SLIDING_WINDOW -> new SlidingWindowRateLimiter(
          name,
          configResolver,
          slidingWindowScript,
          cacheCluster,
          retryExecutor,
          clock
      );
      
      case FIXED_WINDOW -> new FixedWindowRateLimiter(
          name,
          configResolver,
          fixedWindowScript,
          cacheCluster,
          retryExecutor,
          clock
      );
      
      case ADAPTIVE -> {
        // Create base rate limiter for adaptive algorithm
        final RateLimiter baseRateLimiter = new DynamicRateLimiter(
            name + "_base",
            () -> config.toLegacyConfig(),
            tokenBucketScript,
            cacheCluster,
            retryExecutor,
            clock
        );
        
        yield new AdaptiveRateLimiter(
            name,
            configResolver,
            baseRateLimiter,
            retryExecutor,
            clock
        );
      }
      
      case HIERARCHICAL -> {
        final List<RateLimiter> rateLimiters = new ArrayList<>();
        final List<String> limiterNames = new ArrayList<>();
        
        // Create individual rate limiters for each hierarchical level
        final List<RateLimiterConfig> hierarchicalConfigs = config.hierarchicalLimits()
            .orElseThrow(() -> new IllegalArgumentException("Hierarchical limits must be specified for HIERARCHICAL type"));
        
        for (int i = 0; i < hierarchicalConfigs.size(); i++) {
          final RateLimiterConfig levelConfig = hierarchicalConfigs.get(i);
          final String levelName = name + "_level_" + i;
          
          final RateLimiter levelLimiter = new DynamicRateLimiter(
              levelName,
              () -> levelConfig,
              tokenBucketScript,
              cacheCluster,
              retryExecutor,
              clock
          );
          
          rateLimiters.add(levelLimiter);
          limiterNames.add(levelName);
        }
        
        yield new HierarchicalRateLimiter(
            name,
            configResolver,
            rateLimiters,
            limiterNames
        );
      }
    };
  }

  /**
   * Create a rate limiter with backward compatibility for legacy RateLimiterConfig.
   */
  public RateLimiter createRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> legacyConfigResolver) {
    
    final Supplier<EnhancedRateLimiterConfig> enhancedConfigResolver = () -> {
      final RateLimiterConfig legacyConfig = legacyConfigResolver.get();
      return new EnhancedRateLimiterConfig(
          legacyConfig.bucketSize(),
          legacyConfig.permitRegenerationDuration(),
          legacyConfig.failOpen()
      );
    };
    
    return createRateLimiter(name, enhancedConfigResolver);
  }
}