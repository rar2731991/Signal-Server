/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;

/**
 * Factory for creating rate limiters based on the configured algorithm.
 */
public class RateLimiterFactory {

  private final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager;
  private final FaultTolerantRedisClusterClient cacheCluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;
  private final SystemMetrics systemMetrics;

  // Lua scripts for different algorithms
  private final ClusterLuaScript tokenBucketScript;
  private final ClusterLuaScript slidingWindowScript;
  private final ClusterLuaScript fixedWindowScript;
  private final ClusterLuaScript adaptiveScript;

  public RateLimiterFactory(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock,
      final SystemMetrics systemMetrics) {
    this.dynamicConfigurationManager = dynamicConfigurationManager;
    this.cacheCluster = cacheCluster;
    this.retryExecutor = retryExecutor;
    this.clock = clock;
    this.systemMetrics = systemMetrics;

    try {
      this.tokenBucketScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/validate_rate_limit.lua", ScriptOutputType.INTEGER);
      this.slidingWindowScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/sliding_window_rate_limit.lua", ScriptOutputType.INTEGER);
      this.fixedWindowScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/fixed_window_rate_limit.lua", ScriptOutputType.INTEGER);
      this.adaptiveScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/adaptive_rate_limit.lua", ScriptOutputType.INTEGER);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load rate limit scripts", e);
    }
  }

  public RateLimiter createRateLimiter(final RateLimiterDescriptor descriptor) {
    final Supplier<RateLimiterConfig> configResolver =
        () -> dynamicConfigurationManager.getConfiguration().getLimits().getOrDefault(descriptor.id(), descriptor.defaultConfig());

    final RateLimiterConfig config = configResolver.get();
    final RateLimitingAlgorithm algorithm = config.getAlgorithm();

    return switch (algorithm) {
      case TOKEN_BUCKET -> new DynamicRateLimiter(
          descriptor.id(), configResolver, tokenBucketScript, cacheCluster, retryExecutor, clock);
      case SLIDING_WINDOW -> new SlidingWindowRateLimiter(
          descriptor.id(), configResolver, slidingWindowScript, cacheCluster, retryExecutor, clock);
      case FIXED_WINDOW -> new FixedWindowRateLimiter(
          descriptor.id(), configResolver, fixedWindowScript, cacheCluster, retryExecutor, clock);
      case ADAPTIVE -> new AdaptiveRateLimiter(
          descriptor.id(), configResolver, adaptiveScript, cacheCluster, retryExecutor, systemMetrics, clock);
    };
  }
}