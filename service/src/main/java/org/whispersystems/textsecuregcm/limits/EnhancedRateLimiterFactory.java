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
import java.util.concurrent.ScheduledExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;

/**
 * Factory for creating enhanced rate limiters with advanced features like
 * sliding window algorithms, adaptive limits, IP reputation, and behavior analysis.
 */
public class EnhancedRateLimiterFactory {

  private static final Logger logger = LoggerFactory.getLogger(EnhancedRateLimiterFactory.class);

  private final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager;
  final FaultTolerantRedisClusterClient redisClient;
  final ScheduledExecutorService scheduler;
  private final Clock clock;
  
  // Lua scripts for different rate limiting algorithms
  private final ClusterLuaScript slidingWindowScript;
  private final ClusterLuaScript updateReputationScript;
  private final ClusterLuaScript getReputationScript;
  private final ClusterLuaScript updateBehaviorScript;
  private final ClusterLuaScript getBehaviorScript;
  
  // Shared services
  private final SystemLoadMonitor systemLoadMonitor;
  private final ResponseTimeTracker responseTimeTracker;
  private final IpReputationService ipReputationService;
  private final BehaviorAnalyzer behaviorAnalyzer;

  public EnhancedRateLimiterFactory(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final FaultTolerantRedisClusterClient redisClient,
      final ScheduledExecutorService scheduler,
      final Clock clock) {
    this.dynamicConfigurationManager = requireNonNull(dynamicConfigurationManager);
    this.redisClient = requireNonNull(redisClient);
    this.scheduler = requireNonNull(scheduler);
    this.clock = requireNonNull(clock);

    // Initialize Lua scripts
    this.slidingWindowScript = loadScript("lua/validate_sliding_window_rate_limit.lua");
    this.updateReputationScript = loadScript("lua/update_ip_reputation.lua");
    this.getReputationScript = loadScript("lua/get_ip_reputation.lua");
    this.updateBehaviorScript = loadScript("lua/update_behavior_data.lua");
    this.getBehaviorScript = loadScript("lua/get_behavior_data.lua");

    // Initialize shared services
    this.responseTimeTracker = new ResponseTimeTracker();
    this.systemLoadMonitor = new SystemLoadMonitor(scheduler, responseTimeTracker);
    this.ipReputationService = new IpReputationService(
        redisClient,
        updateReputationScript,
        getReputationScript,
        IpReputationConfig.defaultConfig(),
        scheduler,
        clock
    );
    this.behaviorAnalyzer = new BehaviorAnalyzer(
        redisClient,
        updateBehaviorScript,
        getBehaviorScript,
        BehaviorAnalysisConfig.defaultConfig(),
        scheduler,
        clock
    );

    logger.info("Enhanced rate limiter factory initialized with advanced features");
  }

  /**
   * Creates a sliding window rate limiter.
   */
  public SlidingWindowRateLimiter createSlidingWindowRateLimiter(
      final String name,
      final SlidingWindowRateLimiterConfig config) {
    return new SlidingWindowRateLimiter(
        name,
        () -> config,
        slidingWindowScript,
        redisClient,
        scheduler,
        clock
    );
  }

  /**
   * Creates an adaptive rate limiter that adjusts based on system load.
   */
  public AdaptiveRateLimiter createAdaptiveRateLimiter(
      final String name,
      final RateLimiter delegateRateLimiter,
      final AdaptiveRateLimiterConfig config) {
    return new AdaptiveRateLimiter(
        name,
        delegateRateLimiter,
        systemLoadMonitor,
        config,
        scheduler,
        clock
    );
  }

  /**
   * Creates a composite rate limiter that combines multiple algorithms and features.
   */
  public CompositeRateLimiter createCompositeRateLimiter(
      final String name,
      final CompositeRateLimiterConfig config) {
    return new CompositeRateLimiter(
        name,
        config,
        this,
        ipReputationService,
        behaviorAnalyzer,
        clock
    );
  }

  /**
   * Creates an IP reputation-aware rate limiter.
   */
  public IpReputationAwareRateLimiter createIpReputationAwareRateLimiter(
      final String name,
      final RateLimiter baseRateLimiter) {
    return new IpReputationAwareRateLimiter(
        name,
        baseRateLimiter,
        ipReputationService,
        clock
    );
  }

  /**
   * Creates a behavior-aware rate limiter.
   */
  public BehaviorAwareRateLimiter createBehaviorAwareRateLimiter(
      final String name,
      final RateLimiter baseRateLimiter) {
    return new BehaviorAwareRateLimiter(
        name,
        baseRateLimiter,
        behaviorAnalyzer,
        clock
    );
  }

  /**
   * Gets the IP reputation service for manual reputation management.
   */
  public IpReputationService getIpReputationService() {
    return ipReputationService;
  }

  /**
   * Gets the behavior analyzer for manual behavior tracking.
   */
  public BehaviorAnalyzer getBehaviorAnalyzer() {
    return behaviorAnalyzer;
  }

  /**
   * Gets the response time tracker for performance monitoring.
   */
  public ResponseTimeTracker getResponseTimeTracker() {
    return responseTimeTracker;
  }

  /**
   * Gets the system load monitor for adaptive rate limiting.
   */
  public SystemLoadMonitor getSystemLoadMonitor() {
    return systemLoadMonitor;
  }

  private ClusterLuaScript loadScript(final String resourcePath) {
    try {
      return ClusterLuaScript.fromResource(redisClient, resourcePath, ScriptOutputType.INTEGER);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load Lua script: " + resourcePath, e);
    }
  }

  /**
   * Configuration for composite rate limiters that combine multiple algorithms.
   */
  public static class CompositeRateLimiterConfig {
    private final RateLimiterConfig baseConfig;
    private final boolean enableSlidingWindow;
    private final boolean enableAdaptive;
    private final boolean enableIpReputation;
    private final boolean enableBehaviorAnalysis;
    private final SlidingWindowRateLimiterConfig slidingWindowConfig;
    private final AdaptiveRateLimiterConfig adaptiveConfig;

    public CompositeRateLimiterConfig(
        final RateLimiterConfig baseConfig,
        final boolean enableSlidingWindow,
        final boolean enableAdaptive,
        final boolean enableIpReputation,
        final boolean enableBehaviorAnalysis,
        final SlidingWindowRateLimiterConfig slidingWindowConfig,
        final AdaptiveRateLimiterConfig adaptiveConfig) {
      this.baseConfig = requireNonNull(baseConfig);
      this.enableSlidingWindow = enableSlidingWindow;
      this.enableAdaptive = enableAdaptive;
      this.enableIpReputation = enableIpReputation;
      this.enableBehaviorAnalysis = enableBehaviorAnalysis;
      this.slidingWindowConfig = slidingWindowConfig;
      this.adaptiveConfig = adaptiveConfig;
    }

    public static CompositeRateLimiterConfig allFeaturesEnabled(final RateLimiterConfig baseConfig) {
      return new CompositeRateLimiterConfig(
          baseConfig,
          true, // enableSlidingWindow
          true, // enableAdaptive
          true, // enableIpReputation
          true, // enableBehaviorAnalysis
          new SlidingWindowRateLimiterConfig(
              baseConfig.bucketSize(),
              baseConfig.permitRegenerationDuration().multipliedBy(baseConfig.bucketSize()),
              baseConfig.failOpen()
          ),
          AdaptiveRateLimiterConfig.defaultConfig(baseConfig)
      );
    }

    // Getters
    public RateLimiterConfig getBaseConfig() { return baseConfig; }
    public boolean isEnableSlidingWindow() { return enableSlidingWindow; }
    public boolean isEnableAdaptive() { return enableAdaptive; }
    public boolean isEnableIpReputation() { return enableIpReputation; }
    public boolean isEnableBehaviorAnalysis() { return enableBehaviorAnalysis; }
    public SlidingWindowRateLimiterConfig getSlidingWindowConfig() { return slidingWindowConfig; }
    public AdaptiveRateLimiterConfig getAdaptiveConfig() { return adaptiveConfig; }
  }
}