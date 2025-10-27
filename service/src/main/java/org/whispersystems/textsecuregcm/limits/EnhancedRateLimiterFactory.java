/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * Factory for creating enhanced rate limiters based on algorithm configuration.
 */
public class EnhancedRateLimiterFactory {

  private final FaultTolerantRedisClusterClient cacheCluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;
  private final SystemLoadMonitor systemLoadMonitor;
  
  // Cached Lua scripts
  private final ClusterLuaScript tokenBucketScript;
  private final ClusterLuaScript slidingWindowScript;
  private final ClusterLuaScript enhancedScript;

  public EnhancedRateLimiterFactory(
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock,
      final SystemLoadMonitor systemLoadMonitor) {
    this.cacheCluster = cacheCluster;
    this.retryExecutor = retryExecutor;
    this.clock = clock;
    this.systemLoadMonitor = systemLoadMonitor;
    
    // Load Lua scripts
    this.tokenBucketScript = loadScript("lua/validate_rate_limit.lua");
    this.slidingWindowScript = loadScript("lua/validate_sliding_window_rate_limit.lua");
    this.enhancedScript = loadScript("lua/validate_enhanced_rate_limit.lua");
  }

  /**
   * Creates a rate limiter based on the enhanced configuration.
   */
  public RateLimiter createRateLimiter(
      final String name,
      final Supplier<EnhancedRateLimiterConfig> configResolver) {
    
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    return switch (config.algorithm()) {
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
      
      case ADAPTIVE -> new AdaptiveRateLimiter(
          name,
          configResolver,
          systemLoadMonitor,
          enhancedScript,
          cacheCluster,
          retryExecutor,
          clock
      );
      
      case FIXED_WINDOW -> new FixedWindowRateLimiter(
          name,
          configResolver,
          enhancedScript,
          cacheCluster,
          retryExecutor,
          clock
      );
    };
  }

  /**
   * Creates a rate limiter from legacy configuration (backward compatibility).
   */
  public RateLimiter createLegacyRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> legacyConfigResolver) {
    
    final Supplier<EnhancedRateLimiterConfig> enhancedConfigResolver = 
        () -> EnhancedRateLimiterConfig.fromLegacyConfig(legacyConfigResolver.get());
    
    return new DynamicRateLimiter(
        name,
        legacyConfigResolver,
        tokenBucketScript,
        cacheCluster,
        retryExecutor,
        clock
    );
  }

  private ClusterLuaScript loadScript(final String resourcePath) {
    try {
      return ClusterLuaScript.fromResource(cacheCluster, resourcePath, ScriptOutputType.INTEGER);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load rate limit script: " + resourcePath, e);
    }
  }

  /**
   * Gets the system load monitor used by adaptive rate limiters.
   */
  public SystemLoadMonitor getSystemLoadMonitor() {
    return systemLoadMonitor;
  }
}