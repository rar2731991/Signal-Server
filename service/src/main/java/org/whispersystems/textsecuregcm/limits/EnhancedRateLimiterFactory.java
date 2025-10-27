/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.AdaptiveRateLimiterConfig;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.JvmSystemLoadMonitor;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.SystemLoadMonitor;
import org.whispersystems.textsecuregcm.limits.HierarchicalRateLimiter.KeyExtractors;
import org.whispersystems.textsecuregcm.limits.HierarchicalRateLimiter.RateLimiterLevel;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;

/**
 * Enhanced factory for creating various types of rate limiters with advanced features.
 * Supports token bucket, sliding window, hierarchical, and adaptive rate limiting.
 */
public class EnhancedRateLimiterFactory {

  private static final Logger logger = LoggerFactory.getLogger(EnhancedRateLimiterFactory.class);

  private final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager;
  private final FaultTolerantRedisClusterClient cacheCluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;
  private final RateLimitingMetrics rateLimitingMetrics;
  private final SystemLoadMonitor systemLoadMonitor;

  // Lua scripts
  private final ClusterLuaScript tokenBucketScript;
  private final ClusterLuaScript slidingWindowScript;

  public EnhancedRateLimiterFactory(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock) {
    this.dynamicConfigurationManager = requireNonNull(dynamicConfigurationManager);
    this.cacheCluster = requireNonNull(cacheCluster);
    this.retryExecutor = requireNonNull(retryExecutor);
    this.clock = requireNonNull(clock);
    this.rateLimitingMetrics = new RateLimitingMetrics();
    this.systemLoadMonitor = new JvmSystemLoadMonitor();

    try {
      this.tokenBucketScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/validate_rate_limit.lua", ScriptOutputType.INTEGER);
      this.slidingWindowScript = ClusterLuaScript.fromResource(
          cacheCluster, "lua/sliding_window_rate_limit.lua", ScriptOutputType.INTEGER);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load rate limiting Lua scripts", e);
    }

    logger.info("Enhanced rate limiter factory initialized with {} rate limiting types", 
                RateLimiterType.values().length);
  }

  /**
   * Create a standard token bucket rate limiter (compatible with existing DynamicRateLimiter).
   */
  public RateLimiter createTokenBucketRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver) {
    
    validateConfiguration(name, configResolver.get());
    
    return new DynamicRateLimiter(
        name,
        configResolver,
        tokenBucketScript,
        cacheCluster,
        retryExecutor,
        clock);
  }

  /**
   * Create a sliding window rate limiter.
   */
  public RateLimiter createSlidingWindowRateLimiter(
      final String name,
      final Supplier<SlidingWindowRateLimiterConfig> configResolver) {
    
    validateConfiguration(name, configResolver.get());
    
    return new SlidingWindowRateLimiter(
        name,
        configResolver,
        slidingWindowScript,
        cacheCluster,
        retryExecutor,
        clock,
        rateLimitingMetrics);
  }

  /**
   * Create a hierarchical rate limiter with multiple levels.
   */
  public RateLimiter createHierarchicalRateLimiter(
      final String name,
      final List<RateLimiterLevel> levels) {
    
    if (levels.isEmpty()) {
      throw new IllegalArgumentException("At least one rate limiter level must be provided");
    }

    // Validate all level configurations
    for (final RateLimiterLevel level : levels) {
      final RateLimiterConfig config = level.rateLimiter().config();
      validateConfiguration(level.name(), config);
    }

    return new HierarchicalRateLimiter(levels, rateLimitingMetrics);
  }

  /**
   * Create an adaptive rate limiter that adjusts based on system load.
   */
  public RateLimiter createAdaptiveRateLimiter(
      final String name,
      final RateLimiter baseRateLimiter,
      final AdaptiveRateLimiterConfig adaptiveConfig) {
    
    validateConfiguration(name, baseRateLimiter.config());
    
    return new AdaptiveRateLimiter(
        name,
        baseRateLimiter,
        systemLoadMonitor,
        adaptiveConfig,
        rateLimitingMetrics);
  }

  /**
   * Create a composite rate limiter that combines multiple strategies.
   */
  public RateLimiter createCompositeRateLimiter(
      final String name,
      final CompositeRateLimiterConfig config) {
    
    final RateLimiter baseRateLimiter = switch (config.baseType()) {
      case TOKEN_BUCKET -> createTokenBucketRateLimiter(name + "_base", config.tokenBucketConfig());
      case SLIDING_WINDOW -> createSlidingWindowRateLimiter(name + "_base", config.slidingWindowConfig());
    };

    RateLimiter rateLimiter = baseRateLimiter;

    // Add hierarchical layer if configured
    if (config.hierarchicalLevels() != null && !config.hierarchicalLevels().isEmpty()) {
      final List<RateLimiterLevel> levels = config.hierarchicalLevels().stream()
          .map(levelConfig -> new RateLimiterLevel(
              levelConfig.name(),
              createTokenBucketRateLimiter(levelConfig.name(), levelConfig.configSupplier()),
              levelConfig.keyExtractor()))
          .toList();
      
      rateLimiter = createHierarchicalRateLimiter(name + "_hierarchical", levels);
    }

    // Add adaptive layer if configured
    if (config.adaptiveConfig() != null) {
      rateLimiter = createAdaptiveRateLimiter(name + "_adaptive", rateLimiter, config.adaptiveConfig());
    }

    return rateLimiter;
  }

  /**
   * Create a rate limiter for user-specific operations with IP-based fallback.
   */
  public RateLimiter createUserWithIpFallbackRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> userConfigResolver,
      final Supplier<RateLimiterConfig> ipConfigResolver) {
    
    final RateLimiter userLimiter = createTokenBucketRateLimiter(name + "_user", userConfigResolver);
    final RateLimiter ipLimiter = createTokenBucketRateLimiter(name + "_ip", ipConfigResolver);

    final List<RateLimiterLevel> levels = List.of(
        new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
        new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
    );

    return createHierarchicalRateLimiter(name, levels);
  }

  /**
   * Create a rate limiter with burst protection.
   */
  public RateLimiter createBurstProtectedRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> sustainedConfigResolver,
      final Supplier<SlidingWindowRateLimiterConfig> burstConfigResolver) {
    
    final RateLimiter sustainedLimiter = createTokenBucketRateLimiter(name + "_sustained", sustainedConfigResolver);
    final RateLimiter burstLimiter = createSlidingWindowRateLimiter(name + "_burst", burstConfigResolver);

    final List<RateLimiterLevel> levels = List.of(
        new RateLimiterLevel("sustained", sustainedLimiter, KeyExtractors.identity()),
        new RateLimiterLevel("burst", burstLimiter, KeyExtractors.identity())
    );

    return createHierarchicalRateLimiter(name, levels);
  }

  /**
   * Get the metrics instance for monitoring rate limiting performance.
   */
  public RateLimitingMetrics getMetrics() {
    return rateLimitingMetrics;
  }

  /**
   * Get the system load monitor for adaptive rate limiting.
   */
  public SystemLoadMonitor getSystemLoadMonitor() {
    return systemLoadMonitor;
  }

  private void validateConfiguration(final String name, final RateLimiterConfig config) {
    final RateLimiterConfigValidator.ValidationResult result = 
        RateLimiterConfigValidator.validate(config);
    
    if (!result.isValid()) {
      throw new IllegalArgumentException("Invalid rate limiter configuration for '" + name + "': " + 
                                         result.getErrorSummary());
    }

    if (result.hasWarnings()) {
      logger.warn("Rate limiter configuration warnings for '{}': {}", name, result.getWarningSummary());
    }
  }

  private void validateConfiguration(final String name, final SlidingWindowRateLimiterConfig config) {
    final RateLimiterConfigValidator.ValidationResult result = 
        RateLimiterConfigValidator.validate(config);
    
    if (!result.isValid()) {
      throw new IllegalArgumentException("Invalid sliding window rate limiter configuration for '" + name + "': " + 
                                         result.getErrorSummary());
    }

    if (result.hasWarnings()) {
      logger.warn("Sliding window rate limiter configuration warnings for '{}': {}", name, result.getWarningSummary());
    }
  }

  /**
   * Configuration for composite rate limiters.
   */
  public record CompositeRateLimiterConfig(
      RateLimiterType baseType,
      Supplier<RateLimiterConfig> tokenBucketConfig,
      Supplier<SlidingWindowRateLimiterConfig> slidingWindowConfig,
      List<HierarchicalLevelConfig> hierarchicalLevels,
      AdaptiveRateLimiterConfig adaptiveConfig) {
  }

  /**
   * Configuration for hierarchical levels.
   */
  public record HierarchicalLevelConfig(
      String name,
      Supplier<RateLimiterConfig> configSupplier,
      HierarchicalRateLimiter.KeyExtractor keyExtractor) {
  }

  /**
   * Supported rate limiter types.
   */
  public enum RateLimiterType {
    TOKEN_BUCKET,
    SLIDING_WINDOW
  }
}