/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import com.google.common.annotations.VisibleForTesting;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;

/**
 * Enhanced rate limiters that provide advanced rate limiting capabilities including:
 * - Adaptive rate limiting based on system load
 * - Hierarchical rate limiting based on user tiers
 * - Burst capacity management
 * - Circuit breaker pattern for Redis fault tolerance
 * - Comprehensive metrics collection
 */
public class EnhancedRateLimiters extends BaseRateLimiters<RateLimiters.For> {

  private final RateLimitMetricsCollector metricsCollector;
  private final BurstCapacityManager burstCapacityManager;
  private final DefaultSystemLoadMonitor systemLoadMonitor;
  private final Function<UUID, UserTier> userTierLookup;

  public static EnhancedRateLimiters create(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final ScheduledExecutorService metricsExecutor,
      final Function<UUID, UserTier> userTierLookup) {
    return new EnhancedRateLimiters(
        dynamicConfigurationManager,
        defaultScript(cacheCluster),
        cacheCluster,
        retryExecutor,
        metricsExecutor,
        Clock.systemUTC(),
        userTierLookup);
  }

  @VisibleForTesting
  EnhancedRateLimiters(
      final DynamicConfigurationManager<DynamicConfiguration> dynamicConfigurationManager,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cacheCluster,
      final ScheduledExecutorService retryExecutor,
      final ScheduledExecutorService metricsExecutor,
      final Clock clock,
      final Function<UUID, UserTier> userTierLookup) {
    super(RateLimiters.For.values(), dynamicConfigurationManager, validateScript, cacheCluster, retryExecutor, clock);
    
    this.userTierLookup = userTierLookup;
    this.metricsCollector = new RateLimitMetricsCollector(clock, metricsExecutor);
    this.systemLoadMonitor = new DefaultSystemLoadMonitor(clock);
    this.burstCapacityManager = new BurstCapacityManager(
        100, // Default burst size
        Duration.ofSeconds(30), // Burst refill duration
        Duration.ofMinutes(10), // Bucket expiration time
        clock,
        retryExecutor
    );
  }

  /**
   * Creates an enhanced rate limiter for the given descriptor with all advanced features.
   * 
   * @param descriptor the rate limiter descriptor
   * @return an enhanced rate limiter
   */
  public RateLimiter createEnhancedRateLimiter(final RateLimiters.For descriptor) {
    // 1. Start with base dynamic rate limiter
    final RateLimiter baseRateLimiter = forDescriptor(descriptor);
    
    // 2. Add adaptive capabilities for high-traffic limiters
    final RateLimiter adaptiveRateLimiter = shouldUseAdaptive(descriptor) 
        ? new AdaptiveRateLimiter(
            descriptor.id(),
            () -> dynamicConfigurationManager.getConfiguration().getLimits()
                .getOrDefault(descriptor.id(), descriptor.defaultConfig()),
            validateScript,
            cacheCluster,
            retryExecutor,
            clock,
            systemLoadMonitor)
        : baseRateLimiter;
    
    // 3. Add hierarchical capabilities for user-specific limiters
    final RateLimiter hierarchicalRateLimiter = shouldUseHierarchical(descriptor)
        ? new HierarchicalRateLimiter(
            descriptor.id(),
            HierarchicalRateLimiter.createUuidBasedResolver(userTierLookup),
            adaptiveRateLimiter::config,
            validateScript,
            cacheCluster,
            retryExecutor,
            clock)
        : adaptiveRateLimiter;
    
    // 4. Add burst capacity for bursty operations
    final RateLimiter burstCapableRateLimiter = shouldUseBurst(descriptor)
        ? new BurstCapableRateLimiter(
            descriptor.id(),
            hierarchicalRateLimiter,
            burstCapacityManager)
        : hierarchicalRateLimiter;
    
    // 5. Add circuit breaker for Redis fault tolerance
    final CircuitBreakerConfig circuitBreakerConfig = CircuitBreakerConfig.custom()
        .failureRateThreshold(50)
        .waitDurationInOpenState(Duration.ofSeconds(30))
        .slidingWindowSize(10)
        .minimumNumberOfCalls(5)
        .build();
    
    final RateLimiter circuitBreakerRateLimiter = new CircuitBreakerRateLimiter(
        descriptor.id(),
        burstCapableRateLimiter,
        circuitBreakerConfig,
        descriptor.defaultConfig().failOpen(),
        clock
    );
    
    // 6. Add comprehensive instrumentation
    return new InstrumentedRateLimiter(
        descriptor.id(),
        circuitBreakerRateLimiter,
        metricsCollector,
        clock
    );
  }

  /**
   * Determines if adaptive rate limiting should be used for a descriptor.
   * 
   * @param descriptor the rate limiter descriptor
   * @return true if adaptive rate limiting should be used
   */
  private boolean shouldUseAdaptive(final RateLimiters.For descriptor) {
    return switch (descriptor) {
      case MESSAGES, ATTACHMENT, STORIES, PROFILE, INBOUND_MESSAGE_BYTES -> true;
      default -> false;
    };
  }

  /**
   * Determines if hierarchical rate limiting should be used for a descriptor.
   * 
   * @param descriptor the rate limiter descriptor
   * @return true if hierarchical rate limiting should be used
   */
  private boolean shouldUseHierarchical(final RateLimiters.For descriptor) {
    return switch (descriptor) {
      case MESSAGES, ATTACHMENT, BACKUP_ATTACHMENT, STORIES, PROFILE -> true;
      default -> false;
    };
  }

  /**
   * Determines if burst capacity should be used for a descriptor.
   * 
   * @param descriptor the rate limiter descriptor
   * @return true if burst capacity should be used
   */
  private boolean shouldUseBurst(final RateLimiters.For descriptor) {
    return switch (descriptor) {
      case MESSAGES, ATTACHMENT, STORIES, PROFILE, PRE_KEYS -> true;
      default -> false;
    };
  }

  // Enhanced getters that return enhanced rate limiters
  
  public RateLimiter getEnhancedMessagesLimiter() {
    return createEnhancedRateLimiter(RateLimiters.For.MESSAGES);
  }

  public RateLimiter getEnhancedAttachmentLimiter() {
    return createEnhancedRateLimiter(RateLimiters.For.ATTACHMENT);
  }

  public RateLimiter getEnhancedStoriesLimiter() {
    return createEnhancedRateLimiter(RateLimiters.For.STORIES);
  }

  public RateLimiter getEnhancedProfileLimiter() {
    return createEnhancedRateLimiter(RateLimiters.For.PROFILE);
  }

  public RateLimiter getEnhancedPreKeysLimiter() {
    return createEnhancedRateLimiter(RateLimiters.For.PRE_KEYS);
  }

  // Getters for management components
  
  public RateLimitMetricsCollector getMetricsCollector() {
    return metricsCollector;
  }

  public BurstCapacityManager getBurstCapacityManager() {
    return burstCapacityManager;
  }

  public DefaultSystemLoadMonitor getSystemLoadMonitor() {
    return systemLoadMonitor;
  }

  // Standard getters for backward compatibility (delegate to base class)
  
  public RateLimiter getAllocateDeviceLimiter() {
    return forDescriptor(RateLimiters.For.ALLOCATE_DEVICE);
  }

  public RateLimiter getVerifyDeviceLimiter() {
    return forDescriptor(RateLimiters.For.VERIFY_DEVICE);
  }

  public RateLimiter getMessagesLimiter() {
    return forDescriptor(RateLimiters.For.MESSAGES);
  }

  public RateLimiter getPreKeysLimiter() {
    return forDescriptor(RateLimiters.For.PRE_KEYS);
  }

  public RateLimiter getAttachmentLimiter() {
    return forDescriptor(RateLimiters.For.ATTACHMENT);
  }

  public RateLimiter getPinLimiter() {
    return forDescriptor(RateLimiters.For.PIN);
  }

  public RateLimiter getProfileLimiter() {
    return forDescriptor(RateLimiters.For.PROFILE);
  }

  public RateLimiter getStickerPackLimiter() {
    return forDescriptor(RateLimiters.For.STICKER_PACK);
  }

  public RateLimiter getUsernameLookupLimiter() {
    return forDescriptor(RateLimiters.For.USERNAME_LOOKUP);
  }

  public RateLimiter getUsernameLinkLookupLimiter() {
    return forDescriptor(RateLimiters.For.USERNAME_LINK_LOOKUP_PER_IP);
  }

  public RateLimiter getUsernameLinkOperationLimiter() {
    return forDescriptor(RateLimiters.For.USERNAME_LINK_OPERATION);
  }

  public RateLimiter getUsernameSetLimiter() {
    return forDescriptor(RateLimiters.For.USERNAME_SET);
  }

  public RateLimiter getUsernameReserveLimiter() {
    return forDescriptor(RateLimiters.For.USERNAME_RESERVE);
  }

  public RateLimiter getCheckAccountExistenceLimiter() {
    return forDescriptor(RateLimiters.For.CHECK_ACCOUNT_EXISTENCE);
  }

  public RateLimiter getRegistrationLimiter() {
    return forDescriptor(RateLimiters.For.REGISTRATION);
  }

  public RateLimiter getRateLimitResetLimiter() {
    return forDescriptor(RateLimiters.For.RATE_LIMIT_RESET);
  }

  public RateLimiter getCaptchaChallengeAttemptLimiter() {
    return forDescriptor(RateLimiters.For.CAPTCHA_CHALLENGE_ATTEMPT);
  }

  public RateLimiter getCaptchaChallengeSuccessLimiter() {
    return forDescriptor(RateLimiters.For.CAPTCHA_CHALLENGE_SUCCESS);
  }

  public RateLimiter getPushChallengeAttemptLimiter() {
    return forDescriptor(RateLimiters.For.PUSH_CHALLENGE_ATTEMPT);
  }

  public RateLimiter getPushChallengeSuccessLimiter() {
    return forDescriptor(RateLimiters.For.PUSH_CHALLENGE_SUCCESS);
  }

  public RateLimiter getVerificationPushChallengeLimiter() {
    return forDescriptor(RateLimiters.For.VERIFICATION_PUSH_CHALLENGE);
  }

  public RateLimiter getVerificationCaptchaLimiter() {
    return forDescriptor(RateLimiters.For.VERIFICATION_CAPTCHA);
  }

  public RateLimiter getCreateCallLinkLimiter() {
    return forDescriptor(RateLimiters.For.CREATE_CALL_LINK);
  }

  public RateLimiter getCallEndpointLimiter() {
    return forDescriptor(RateLimiters.For.GET_CALLING_RELAYS);
  }

  public RateLimiter getInboundMessageBytes() {
    return forDescriptor(RateLimiters.For.INBOUND_MESSAGE_BYTES);
  }

  public RateLimiter getStoriesLimiter() {
    return forDescriptor(RateLimiters.For.STORIES);
  }

  public RateLimiter getWaitForLinkedDeviceLimiter() {
    return forDescriptor(RateLimiters.For.WAIT_FOR_LINKED_DEVICE);
  }

  public RateLimiter getUploadTransferArchiveLimiter() {
    return forDescriptor(RateLimiters.For.UPLOAD_TRANSFER_ARCHIVE);
  }

  public RateLimiter getWaitForTransferArchiveLimiter() {
    return forDescriptor(RateLimiters.For.WAIT_FOR_TRANSFER_ARCHIVE);
  }

  public RateLimiter getKeyTransparencySearchLimiter() {
    return forDescriptor(RateLimiters.For.KEY_TRANSPARENCY_SEARCH_PER_IP);
  }

  public RateLimiter getKeyTransparencyDistinguishedLimiter() {
    return forDescriptor(RateLimiters.For.KEY_TRANSPARENCY_DISTINGUISHED_PER_IP);
  }

  public RateLimiter getKeyTransparencyMonitorLimiter() {
    return forDescriptor(RateLimiters.For.KEY_TRANSPARENCY_MONITOR_PER_IP);
  }

  public RateLimiter getSubmitCallQualitySurveyLimiter() {
    return forDescriptor(RateLimiters.For.SUBMIT_CALL_QUALITY_SURVERY);
  }
}