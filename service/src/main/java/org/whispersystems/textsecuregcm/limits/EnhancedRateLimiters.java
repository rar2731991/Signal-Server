/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import com.google.common.annotations.VisibleForTesting;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimiterConfig;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;

/**
 * Enhanced rate limiters with support for multiple algorithms and advanced features.
 * Extends the existing RateLimiters with new algorithm support while maintaining backward compatibility.
 */
public class EnhancedRateLimiters extends BaseRateLimiters<EnhancedRateLimiters.For> {

  public enum For implements RateLimiterDescriptor {
    // Enhanced versions of existing rate limiters with new algorithms
    MESSAGES_SLIDING_WINDOW("messagesSlidingWindow", new EnhancedRateLimiterConfig(
        60, Duration.ofSeconds(1), Duration.ofMinutes(1), true)),
    
    MESSAGES_ADAPTIVE("messagesAdaptive", new EnhancedRateLimiterConfig(
        60, Duration.ofSeconds(1), true, 
        new AdaptiveRateLimiterConfig(0.5, 5.0, 0.2, 0.7, 0.1, Duration.ofMinutes(2)))),
    
    ATTACHMENT_FIXED_WINDOW("attachmentFixedWindow", new EnhancedRateLimiterConfig(
        RateLimiterType.FIXED_WINDOW, 50, Duration.ofMillis(1200), true,
        Optional.of(Duration.ofMinutes(1)), Optional.empty(), Optional.empty(),
        Optional.empty(), Optional.empty(), Optional.empty(), false, Optional.empty(), Optional.empty())),
    
    // Hierarchical rate limiter for user + IP + global limits
    USER_IP_GLOBAL_HIERARCHICAL("userIpGlobalHierarchical", new EnhancedRateLimiterConfig(
        RateLimiterType.HIERARCHICAL, 100, Duration.ofSeconds(1), false,
        Optional.empty(), Optional.empty(), Optional.empty(),
        Optional.of(List.of(
            new RateLimiterConfig(10, Duration.ofSeconds(1), false),   // User limit
            new RateLimiterConfig(100, Duration.ofSeconds(1), false),  // IP limit  
            new RateLimiterConfig(10000, Duration.ofSeconds(1), false) // Global limit
        )), Optional.empty(), Optional.empty(), false, Optional.empty(), Optional.empty())),
    
    // Geographic rate limiting example
    REGISTRATION_GEOGRAPHIC("registrationGeographic", new EnhancedRateLimiterConfig(
        RateLimiterType.TOKEN_BUCKET, 6, Duration.ofSeconds(30), false,
        Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        Optional.of(java.util.Map.of(
            "US", new RateLimiterConfig(10, Duration.ofSeconds(30), false),
            "EU", new RateLimiterConfig(8, Duration.ofSeconds(30), false),
            "DEFAULT", new RateLimiterConfig(6, Duration.ofSeconds(30), false)
        )), Optional.empty(), false, Optional.empty(), Optional.empty())),
    
    // Time-based rate limiting example
    PROFILE_TIME_BASED("profileTimeBased", new EnhancedRateLimiterConfig(
        RateLimiterType.TOKEN_BUCKET, 4320, Duration.ofSeconds(20), true,
        Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        Optional.of(java.util.Map.of(
            "PEAK_HOURS", new RateLimiterConfig(2000, Duration.ofSeconds(30), true),
            "OFF_HOURS", new RateLimiterConfig(6000, Duration.ofSeconds(15), true),
            "DEFAULT", new RateLimiterConfig(4320, Duration.ofSeconds(20), true)
        )), false, Optional.empty(), Optional.empty())),
    
    // Cached rate limiter for high-frequency operations
    INBOUND_MESSAGE_BYTES_CACHED("inboundMessageBytesCached", new EnhancedRateLimiterConfig(
        RateLimiterType.TOKEN_BUCKET, 128 * 1024 * 1024, Duration.ofNanos(500_000), true,
        Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
        true, Optional.of(10000), Optional.of(Duration.ofSeconds(30))));

    private final String id;
    private final EnhancedRateLimiterConfig defaultConfig;

    For(final String id, final EnhancedRateLimiterConfig defaultConfig) {
      this.id = id;
      this.defaultConfig = defaultConfig;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public RateLimiterConfig defaultConfig() {
      return defaultConfig.toLegacyConfig();
    }

    public EnhancedRateLimiterConfig defaultEnhancedConfig() {
      return defaultConfig;
    }
  }

  private final RateLimiterFactory rateLimiterFactory;
  private final RateLimitMonitoringService monitoringService;

  public static EnhancedRateLimiters create(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor) {
    return new EnhancedRateLimiters(
        dynamicConfigurationManager, 
        cacheCluster, 
        retryExecutor, 
        Clock.systemUTC());
  }

  @VisibleForTesting
  EnhancedRateLimiters(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock) {
    super(For.values(), dynamicConfigurationManager, defaultScript(cacheCluster), cacheCluster, retryExecutor, clock);
    
    this.rateLimiterFactory = new RateLimiterFactory(cacheCluster, retryExecutor, clock);
    this.monitoringService = new RateLimitMonitoringService();
    
    // Register all rate limiters for monitoring
    for (For descriptor : For.values()) {
      final RateLimiter rateLimiter = forDescriptor(descriptor);
      monitoringService.registerRateLimiter(
          descriptor.id(), 
          rateLimiter, 
          descriptor.defaultEnhancedConfig().type().name().toLowerCase()
      );
    }
  }

  /**
   * Create an enhanced rate limiter using the factory.
   */
  public RateLimiter createEnhancedRateLimiter(final String name, final EnhancedRateLimiterConfig config) {
    return rateLimiterFactory.createRateLimiter(name, () -> config);
  }

  /**
   * Get the monitoring service for rate limiter insights.
   */
  public RateLimitMonitoringService getMonitoringService() {
    return monitoringService;
  }

  // Enhanced rate limiter getters
  public RateLimiter getMessagesSlidingWindowLimiter() {
    return forDescriptor(For.MESSAGES_SLIDING_WINDOW);
  }

  public RateLimiter getMessagesAdaptiveLimiter() {
    return forDescriptor(For.MESSAGES_ADAPTIVE);
  }

  public RateLimiter getAttachmentFixedWindowLimiter() {
    return forDescriptor(For.ATTACHMENT_FIXED_WINDOW);
  }

  public RateLimiter getUserIpGlobalHierarchicalLimiter() {
    return forDescriptor(For.USER_IP_GLOBAL_HIERARCHICAL);
  }

  public RateLimiter getRegistrationGeographicLimiter() {
    return forDescriptor(For.REGISTRATION_GEOGRAPHIC);
  }

  public RateLimiter getProfileTimeBasedLimiter() {
    return forDescriptor(For.PROFILE_TIME_BASED);
  }

  public RateLimiter getInboundMessageBytesCachedLimiter() {
    return forDescriptor(For.INBOUND_MESSAGE_BYTES_CACHED);
  }

  /**
   * Create a custom hierarchical rate limiter for specific use cases.
   */
  public RateLimiter createHierarchicalLimiter(
      final String name,
      final RateLimiterConfig userLimit,
      final RateLimiterConfig ipLimit,
      final RateLimiterConfig globalLimit) {
    
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.HIERARCHICAL,
        globalLimit.bucketSize(),
        globalLimit.permitRegenerationDuration(),
        globalLimit.failOpen(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.of(List.of(userLimit, ipLimit, globalLimit)),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
    
    return rateLimiterFactory.createRateLimiter(name, () -> config);
  }

  /**
   * Create an adaptive rate limiter with custom parameters.
   */
  public RateLimiter createAdaptiveLimiter(
      final String name,
      final int bucketSize,
      final Duration permitRegenerationDuration,
      final double minRate,
      final double maxRate,
      final double adjustmentFactor,
      final Duration adjustmentInterval) {
    
    final AdaptiveRateLimiterConfig adaptiveConfig = new AdaptiveRateLimiterConfig(
        minRate, maxRate, adjustmentFactor, 0.7, 0.1, adjustmentInterval
    );
    
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        bucketSize, permitRegenerationDuration, false, adaptiveConfig
    );
    
    return rateLimiterFactory.createRateLimiter(name, () -> config);
  }
}