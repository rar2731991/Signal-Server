/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimitConfig;
import org.whispersystems.textsecuregcm.limits.SystemLoadMonitor.MockSystemLoadMonitor;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class EnhancedRateLimiterFactoryTest {

  private EnhancedRateLimiterFactory factory;
  private FaultTolerantRedisClusterClient mockCluster;
  private ScheduledExecutorService mockExecutor;
  private MutableClock clock;
  private MockSystemLoadMonitor mockLoadMonitor;

  @BeforeEach
  void setUp() throws IOException {
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    mockLoadMonitor = new MockSystemLoadMonitor();
    
    // Mock the ClusterLuaScript.fromResource method
    final ClusterLuaScript mockScript = mock(ClusterLuaScript.class);
    when(ClusterLuaScript.fromResource(any(FaultTolerantRedisClusterClient.class), anyString(), any(ScriptOutputType.class)))
        .thenReturn(mockScript);
    
    factory = new EnhancedRateLimiterFactory(mockCluster, mockExecutor, clock, mockLoadMonitor);
  }

  @Test
  void testCreateTokenBucketRateLimiter() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        100, Duration.ofSeconds(1), false);
    final Supplier<EnhancedRateLimiterConfig> configSupplier = () -> config;
    
    final RateLimiter rateLimiter = factory.createRateLimiter("test", configSupplier);
    
    assertNotNull(rateLimiter);
    assertInstanceOf(DynamicRateLimiter.class, rateLimiter);
    assertEquals(100, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateSlidingWindowRateLimiter() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.slidingWindow(
        50, Duration.ofMinutes(1), 10, false);
    final Supplier<EnhancedRateLimiterConfig> configSupplier = () -> config;
    
    final RateLimiter rateLimiter = factory.createRateLimiter("test", configSupplier);
    
    assertNotNull(rateLimiter);
    assertInstanceOf(SlidingWindowRateLimiter.class, rateLimiter);
    assertEquals(50, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateAdaptiveRateLimiter() {
    final AdaptiveRateLimitConfig adaptiveConfig = AdaptiveRateLimitConfig.defaultConfig();
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.adaptive(
        100, Duration.ofSeconds(1), false, adaptiveConfig);
    final Supplier<EnhancedRateLimiterConfig> configSupplier = () -> config;
    
    final RateLimiter rateLimiter = factory.createRateLimiter("test", configSupplier);
    
    assertNotNull(rateLimiter);
    assertInstanceOf(AdaptiveRateLimiter.class, rateLimiter);
    assertEquals(100, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateFixedWindowRateLimiter() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.FIXED_WINDOW,
        100,
        Duration.ofMinutes(1),
        false,
        java.util.Optional.of(Duration.ofMinutes(1)),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty()
    );
    final Supplier<EnhancedRateLimiterConfig> configSupplier = () -> config;
    
    final RateLimiter rateLimiter = factory.createRateLimiter("test", configSupplier);
    
    assertNotNull(rateLimiter);
    assertInstanceOf(FixedWindowRateLimiter.class, rateLimiter);
    assertEquals(100, rateLimiter.config().bucketSize());
  }

  @Test
  void testCreateLegacyRateLimiter() {
    final RateLimiterConfig legacyConfig = new RateLimiterConfig(50, Duration.ofSeconds(2), true);
    final Supplier<RateLimiterConfig> legacyConfigSupplier = () -> legacyConfig;
    
    final RateLimiter rateLimiter = factory.createLegacyRateLimiter("test", legacyConfigSupplier);
    
    assertNotNull(rateLimiter);
    assertInstanceOf(DynamicRateLimiter.class, rateLimiter);
    assertEquals(50, rateLimiter.config().bucketSize());
    assertEquals(Duration.ofSeconds(2), rateLimiter.config().permitRegenerationDuration());
    assertEquals(true, rateLimiter.config().failOpen());
  }

  @Test
  void testGetSystemLoadMonitor() {
    final SystemLoadMonitor loadMonitor = factory.getSystemLoadMonitor();
    
    assertNotNull(loadMonitor);
    assertInstanceOf(MockSystemLoadMonitor.class, loadMonitor);
  }

  @Test
  void testFactoryWithDifferentConfigurations() {
    // Test that the factory can handle switching between different algorithm types
    final Supplier<EnhancedRateLimiterConfig> dynamicConfigSupplier = new Supplier<>() {
      private RateLimitAlgorithm currentAlgorithm = RateLimitAlgorithm.TOKEN_BUCKET;
      
      @Override
      public EnhancedRateLimiterConfig get() {
        return switch (currentAlgorithm) {
          case TOKEN_BUCKET -> EnhancedRateLimiterConfig.tokenBucket(100, Duration.ofSeconds(1), false);
          case SLIDING_WINDOW -> EnhancedRateLimiterConfig.slidingWindow(50, Duration.ofMinutes(1), 10, false);
          case ADAPTIVE -> EnhancedRateLimiterConfig.adaptive(100, Duration.ofSeconds(1), false, AdaptiveRateLimitConfig.defaultConfig());
          case FIXED_WINDOW -> new EnhancedRateLimiterConfig(
              RateLimitAlgorithm.FIXED_WINDOW, 100, Duration.ofMinutes(1), false,
              java.util.Optional.of(Duration.ofMinutes(1)), java.util.Optional.empty(),
              java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty());
        };
      }
      
      public void setAlgorithm(RateLimitAlgorithm algorithm) {
        this.currentAlgorithm = algorithm;
      }
    };
    
    // Test token bucket
    RateLimiter rateLimiter = factory.createRateLimiter("test", dynamicConfigSupplier);
    assertInstanceOf(DynamicRateLimiter.class, rateLimiter);
    
    // Test sliding window
    dynamicConfigSupplier.setAlgorithm(RateLimitAlgorithm.SLIDING_WINDOW);
    rateLimiter = factory.createRateLimiter("test", dynamicConfigSupplier);
    assertInstanceOf(SlidingWindowRateLimiter.class, rateLimiter);
    
    // Test adaptive
    dynamicConfigSupplier.setAlgorithm(RateLimitAlgorithm.ADAPTIVE);
    rateLimiter = factory.createRateLimiter("test", dynamicConfigSupplier);
    assertInstanceOf(AdaptiveRateLimiter.class, rateLimiter);
    
    // Test fixed window
    dynamicConfigSupplier.setAlgorithm(RateLimitAlgorithm.FIXED_WINDOW);
    rateLimiter = factory.createRateLimiter("test", dynamicConfigSupplier);
    assertInstanceOf(FixedWindowRateLimiter.class, rateLimiter);
  }
}