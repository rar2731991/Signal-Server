/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimitConfig;

class EnhancedRateLimiterConfigTest {

  @Test
  void testTokenBucketConfig() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        100, Duration.ofSeconds(1), true);
    
    assertEquals(RateLimitAlgorithm.TOKEN_BUCKET, config.algorithm());
    assertEquals(100, config.bucketSize());
    assertEquals(Duration.ofSeconds(1), config.permitRegenerationDuration());
    assertTrue(config.failOpen());
    assertTrue(config.windowSize().isEmpty());
    assertTrue(config.windowPrecision().isEmpty());
    assertTrue(config.adaptiveConfig().isEmpty());
  }

  @Test
  void testSlidingWindowConfig() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.slidingWindow(
        50, Duration.ofMinutes(1), 10, false);
    
    assertEquals(RateLimitAlgorithm.SLIDING_WINDOW, config.algorithm());
    assertEquals(50, config.bucketSize());
    assertFalse(config.failOpen());
    assertEquals(Duration.ofMinutes(1), config.windowSize().get());
    assertEquals(10, config.windowPrecision().get().intValue());
  }

  @Test
  void testAdaptiveConfig() {
    final AdaptiveRateLimitConfig adaptiveConfig = AdaptiveRateLimitConfig.defaultConfig();
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.adaptive(
        100, Duration.ofSeconds(1), true, adaptiveConfig);
    
    assertEquals(RateLimitAlgorithm.ADAPTIVE, config.algorithm());
    assertEquals(100, config.bucketSize());
    assertTrue(config.failOpen());
    assertTrue(config.adaptiveConfig().isPresent());
    assertEquals(0.8, config.adaptiveConfig().get().loadThresholdHigh());
    assertEquals(0.3, config.adaptiveConfig().get().loadThresholdLow());
  }

  @Test
  void testLegacyConfigConversion() {
    final RateLimiterConfig legacyConfig = new RateLimiterConfig(50, Duration.ofSeconds(2), false);
    final EnhancedRateLimiterConfig enhancedConfig = EnhancedRateLimiterConfig.fromLegacyConfig(legacyConfig);
    
    assertEquals(RateLimitAlgorithm.TOKEN_BUCKET, enhancedConfig.algorithm());
    assertEquals(50, enhancedConfig.bucketSize());
    assertEquals(Duration.ofSeconds(2), enhancedConfig.permitRegenerationDuration());
    assertFalse(enhancedConfig.failOpen());
    
    final RateLimiterConfig convertedBack = enhancedConfig.toLegacyConfig();
    assertEquals(legacyConfig.bucketSize(), convertedBack.bucketSize());
    assertEquals(legacyConfig.permitRegenerationDuration(), convertedBack.permitRegenerationDuration());
    assertEquals(legacyConfig.failOpen(), convertedBack.failOpen());
  }

  @Test
  void testLeakRateCalculation() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        100, Duration.ofSeconds(1), true);
    
    final double expectedRate = 1.0 / (Duration.ofSeconds(1).toNanos() / 1e6);
    assertEquals(expectedRate, config.leakRatePerMillis(), 0.0001);
  }

  @Test
  void testValidation() {
    // Valid token bucket config
    final EnhancedRateLimiterConfig tokenBucketConfig = EnhancedRateLimiterConfig.tokenBucket(
        100, Duration.ofSeconds(1), true);
    assertTrue(tokenBucketConfig.hasPositiveRegenerationRate());
    assertTrue(tokenBucketConfig.hasValidWindowConfiguration());
    assertTrue(tokenBucketConfig.hasValidAdaptiveConfiguration());

    // Valid sliding window config
    final EnhancedRateLimiterConfig slidingWindowConfig = EnhancedRateLimiterConfig.slidingWindow(
        50, Duration.ofMinutes(1), 10, false);
    assertTrue(slidingWindowConfig.hasPositiveRegenerationRate());
    assertTrue(slidingWindowConfig.hasValidWindowConfiguration());
    assertTrue(slidingWindowConfig.hasValidAdaptiveConfiguration());

    // Valid adaptive config
    final EnhancedRateLimiterConfig adaptiveConfig = EnhancedRateLimiterConfig.adaptive(
        100, Duration.ofSeconds(1), true, AdaptiveRateLimitConfig.defaultConfig());
    assertTrue(adaptiveConfig.hasPositiveRegenerationRate());
    assertTrue(adaptiveConfig.hasValidWindowConfiguration());
    assertTrue(adaptiveConfig.hasValidAdaptiveConfiguration());
  }

  @Test
  void testInvalidSlidingWindowConfig() {
    // Missing window size for sliding window should be invalid
    final EnhancedRateLimiterConfig invalidConfig = new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.SLIDING_WINDOW,
        100,
        Duration.ofSeconds(1),
        true,
        Optional.empty(), // Missing window size
        Optional.of(10),
        Optional.empty(),
        Optional.empty(),
        Optional.empty()
    );
    
    assertFalse(invalidConfig.hasValidWindowConfiguration());
  }

  @Test
  void testInvalidAdaptiveConfig() {
    // Missing adaptive config for adaptive algorithm should be invalid
    final EnhancedRateLimiterConfig invalidConfig = new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.ADAPTIVE,
        100,
        Duration.ofSeconds(1),
        true,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(), // Missing adaptive config
        Optional.empty()
    );
    
    assertFalse(invalidConfig.hasValidAdaptiveConfiguration());
  }

  @Test
  void testAdaptiveRateLimitConfigDefaults() {
    final AdaptiveRateLimitConfig config = AdaptiveRateLimitConfig.defaultConfig();
    
    assertEquals(0.8, config.loadThresholdHigh());
    assertEquals(0.3, config.loadThresholdLow());
    assertEquals(0.5, config.adjustmentFactor());
    assertEquals(1, config.minBucketSize());
    assertEquals(1000, config.maxBucketSize());
    assertEquals(Duration.ofMinutes(1), config.adjustmentInterval());
  }
}