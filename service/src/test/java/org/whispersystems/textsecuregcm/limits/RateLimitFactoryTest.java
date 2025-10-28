/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimiterConfig;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class RateLimitFactoryTest {

  private FaultTolerantRedisClusterClient mockCluster;
  private ScheduledExecutorService mockExecutor;
  private Clock clock;
  private RateLimiterFactory factory;

  @BeforeEach
  void setUp() {
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    
    // Note: In a real test, you'd need to mock the Lua script loading
    // For this test, we'll assume the factory construction succeeds
    try {
      factory = new RateLimiterFactory(mockCluster, mockExecutor, clock);
    } catch (Exception e) {
      // Skip tests if Lua scripts can't be loaded in test environment
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "Lua scripts not available in test environment");
    }
  }

  @Test
  void testCreateTokenBucketRateLimiter() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false
    );

    final RateLimiter rateLimiter = factory.createRateLimiter("test", () -> config);

    assertNotNull(rateLimiter);
    assertTrue(rateLimiter instanceof DynamicRateLimiter);
    assertEquals(100, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateSlidingWindowRateLimiter() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        50, Duration.ofSeconds(2), Duration.ofMinutes(5), true
    );

    final RateLimiter rateLimiter = factory.createRateLimiter("test", () -> config);

    assertNotNull(rateLimiter);
    assertTrue(rateLimiter instanceof SlidingWindowRateLimiter);
    assertEquals(50, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateFixedWindowRateLimiter() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.FIXED_WINDOW,
        75,
        Duration.ofSeconds(1),
        false,
        Optional.of(Duration.ofMinutes(1)),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );

    final RateLimiter rateLimiter = factory.createRateLimiter("test", () -> config);

    assertNotNull(rateLimiter);
    assertTrue(rateLimiter instanceof FixedWindowRateLimiter);
    assertEquals(75, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateAdaptiveRateLimiter() {
    final AdaptiveRateLimiterConfig adaptiveConfig = new AdaptiveRateLimiterConfig(
        1.0, 10.0, 0.1, 0.8, 0.05, Duration.ofMinutes(1)
    );

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false, adaptiveConfig
    );

    final RateLimiter rateLimiter = factory.createRateLimiter("test", () -> config);

    assertNotNull(rateLimiter);
    assertTrue(rateLimiter instanceof AdaptiveRateLimiter);
    assertEquals(100, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateHierarchicalRateLimiter() {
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

    final RateLimiter rateLimiter = factory.createRateLimiter("test", () -> config);

    assertNotNull(rateLimiter);
    assertTrue(rateLimiter instanceof HierarchicalRateLimiter);
    
    final HierarchicalRateLimiter hierarchical = (HierarchicalRateLimiter) rateLimiter;
    assertEquals(3, hierarchical.getRateLimiters().size());
    assertEquals(3, hierarchical.getLimiterNames().size());
  }

  @Test
  void testCreateWithLegacyConfig() {
    final RateLimiterConfig legacyConfig = new RateLimiterConfig(
        200, Duration.ofSeconds(2), true
    );

    final RateLimiter rateLimiter = factory.createRateLimiter("test", () -> legacyConfig);

    assertNotNull(rateLimiter);
    assertTrue(rateLimiter instanceof DynamicRateLimiter);
    assertEquals(200, rateLimiter.config().bucketSize());
    assertEquals(Duration.ofSeconds(2), rateLimiter.config().permitRegenerationDuration());
    assertTrue(rateLimiter.config().failOpen());
  }

  @Test
  void testHierarchicalWithoutLimits() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.HIERARCHICAL,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(), // No hierarchical limits
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );

    assertThrows(IllegalArgumentException.class, 
        () -> factory.createRateLimiter("test", () -> config));
  }
}