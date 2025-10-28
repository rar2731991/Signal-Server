/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimiterConfig;

class EnhancedRateLimiterConfigTest {

  @Test
  void testTokenBucketConfig() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false
    );
    
    assertEquals(RateLimiterType.TOKEN_BUCKET, config.type());
    assertEquals(100, config.bucketSize());
    assertEquals(Duration.ofSeconds(1), config.permitRegenerationDuration());
    assertFalse(config.failOpen());
    assertTrue(config.hasPositiveRegenerationRate());
    assertTrue(config.hasValidWindowSize());
    assertTrue(config.hasValidAdaptiveConfig());
    assertTrue(config.hasValidHierarchicalLimits());
  }

  @Test
  void testSlidingWindowConfig() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        50, Duration.ofSeconds(2), Duration.ofMinutes(5), true
    );
    
    assertEquals(RateLimiterType.SLIDING_WINDOW, config.type());
    assertEquals(50, config.bucketSize());
    assertEquals(Duration.ofSeconds(2), config.permitRegenerationDuration());
    assertTrue(config.failOpen());
    assertEquals(Optional.of(Duration.ofMinutes(5)), config.windowSize());
    assertTrue(config.hasValidWindowSize());
  }

  @Test
  void testAdaptiveConfig() {
    final AdaptiveRateLimiterConfig adaptiveConfig = new AdaptiveRateLimiterConfig(
        1.0, 10.0, 0.1, 0.8, 0.05, Duration.ofMinutes(1)
    );
    
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false, adaptiveConfig
    );
    
    assertEquals(RateLimiterType.ADAPTIVE, config.type());
    assertTrue(config.adaptiveConfig().isPresent());
    assertEquals(adaptiveConfig, config.adaptiveConfig().get());
    assertTrue(config.hasValidAdaptiveConfig());
  }

  @Test
  void testHierarchicalConfig() {
    final List<RateLimiterConfig> hierarchicalLimits = List.of(
        new RateLimiterConfig(10, Duration.ofSeconds(1), false),
        new RateLimiterConfig(100, Duration.ofMinutes(1), false),
        new RateLimiterConfig(1000, Duration.ofHours(1), false)
    );
    
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.HIERARCHICAL,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.of(hierarchicalLimits),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
    
    assertEquals(RateLimiterType.HIERARCHICAL, config.type());
    assertTrue(config.hierarchicalLimits().isPresent());
    assertEquals(3, config.hierarchicalLimits().get().size());
    assertTrue(config.hasValidHierarchicalLimits());
  }

  @Test
  void testCacheConfig() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.TOKEN_BUCKET,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        true,
        Optional.of(1000),
        Optional.of(Duration.ofMinutes(5))
    );
    
    assertTrue(config.enableLocalCache());
    assertEquals(Optional.of(1000), config.cacheSize());
    assertEquals(Optional.of(Duration.ofMinutes(5)), config.cacheTtl());
    assertTrue(config.hasValidCacheConfig());
  }

  @Test
  void testInvalidConfigurations() {
    // Invalid sliding window without window size
    assertFalse(new EnhancedRateLimiterConfig(
        RateLimiterType.SLIDING_WINDOW,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    ).hasValidWindowSize());

    // Invalid adaptive without adaptive config
    assertFalse(new EnhancedRateLimiterConfig(
        RateLimiterType.ADAPTIVE,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    ).hasValidAdaptiveConfig());

    // Invalid hierarchical without hierarchical limits
    assertFalse(new EnhancedRateLimiterConfig(
        RateLimiterType.HIERARCHICAL,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    ).hasValidHierarchicalLimits());

    // Invalid cache config
    assertFalse(new EnhancedRateLimiterConfig(
        RateLimiterType.TOKEN_BUCKET,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        true,
        Optional.empty(), // Missing cache size
        Optional.of(Duration.ofMinutes(5))
    ).hasValidCacheConfig());
  }

  @Test
  void testLegacyConfigConversion() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), true
    );
    
    final RateLimiterConfig legacyConfig = config.toLegacyConfig();
    assertEquals(100, legacyConfig.bucketSize());
    assertEquals(Duration.ofSeconds(1), legacyConfig.permitRegenerationDuration());
    assertTrue(legacyConfig.failOpen());
  }

  @Test
  void testLeakRateCalculation() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false
    );
    
    assertEquals(0.001, config.leakRatePerMillis(), 0.0001);
  }
}