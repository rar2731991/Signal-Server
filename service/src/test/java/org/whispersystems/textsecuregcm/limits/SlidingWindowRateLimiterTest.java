/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class SlidingWindowRateLimiterTest {

  private ClusterLuaScript mockScript;
  private FaultTolerantRedisClusterClient mockRedisClient;
  private ScheduledExecutorService mockExecutor;
  private MutableClock clock;
  private SlidingWindowRateLimiterConfig config;
  private SlidingWindowRateLimiter rateLimiter;

  @BeforeEach
  void setUp() {
    mockScript = mock(ClusterLuaScript.class);
    mockRedisClient = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    
    config = new SlidingWindowRateLimiterConfig(
        10,                      // maxRequests
        Duration.ofMinutes(1),   // windowDuration
        false                    // failOpen
    );

    rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> config,
        mockScript,
        mockRedisClient,
        mockExecutor,
        clock
    );
  }

  @Test
  void testValidateWithinLimit() {
    // Mock Redis script to return current count of 5 (within limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(5L);

    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 3));
  }

  @Test
  void testValidateExceedsLimit() {
    // Mock Redis script to return current count of 12 (exceeds limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(12L);

    assertThrows(RateLimitExceededException.class, 
        () -> rateLimiter.validate("test-key", 3));
  }

  @Test
  void testValidateAsyncWithinLimit() {
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(5L));

    assertDoesNotThrow(() -> 
        rateLimiter.validateAsync("test-key", 3).toCompletableFuture().join());
  }

  @Test
  void testValidateAsyncExceedsLimit() {
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(12L));

    assertThrows(Exception.class, () -> 
        rateLimiter.validateAsync("test-key", 3).toCompletableFuture().join());
  }

  @Test
  void testHasAvailablePermits() {
    when(mockScript.execute(anyList(), anyList())).thenReturn(5L);

    assertTrue(rateLimiter.hasAvailablePermits("test-key", 3));
    assertFalse(rateLimiter.hasAvailablePermits("test-key", 8));
  }

  @Test
  void testHasAvailablePermitsAsync() {
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(5L));

    assertTrue(rateLimiter.hasAvailablePermitsAsync("test-key", 3)
        .toCompletableFuture().join());
    assertFalse(rateLimiter.hasAvailablePermitsAsync("test-key", 8)
        .toCompletableFuture().join());
  }

  @Test
  void testFailOpenBehavior() {
    final SlidingWindowRateLimiterConfig failOpenConfig = 
        new SlidingWindowRateLimiterConfig(10, Duration.ofMinutes(1), true);
    
    final SlidingWindowRateLimiter failOpenLimiter = new SlidingWindowRateLimiter(
        "test-fail-open",
        () -> failOpenConfig,
        mockScript,
        mockRedisClient,
        mockExecutor,
        clock
    );

    // Mock Redis script to throw exception
    when(mockScript.execute(anyList(), anyList()))
        .thenThrow(new RuntimeException("Redis error"));

    // Should not throw exception when fail-open is enabled
    assertDoesNotThrow(() -> failOpenLimiter.validate("test-key", 1));
    assertTrue(failOpenLimiter.hasAvailablePermits("test-key", 1));
  }

  @Test
  void testConfigConversion() {
    final RateLimiterConfig convertedConfig = rateLimiter.config();
    
    assertEquals(10, convertedConfig.bucketSize());
    assertEquals(Duration.ofSeconds(6), convertedConfig.permitRegenerationDuration());
    assertFalse(convertedConfig.failOpen());
  }

  @Test
  void testSlidingWindowConfigValidation() {
    // Test valid configuration
    final SlidingWindowRateLimiterConfig validConfig = 
        new SlidingWindowRateLimiterConfig(100, Duration.ofMinutes(5), false);
    assertTrue(validConfig.hasPositiveWindowDuration());
    assertTrue(validConfig.hasReasonableWindowDuration());

    // Test invalid window duration
    final SlidingWindowRateLimiterConfig invalidConfig = 
        new SlidingWindowRateLimiterConfig(100, Duration.ofMillis(500), false);
    assertFalse(invalidConfig.hasReasonableWindowDuration());
  }

  @Test
  void testRequestsPerSecondCalculation() {
    final SlidingWindowRateLimiterConfig testConfig = 
        new SlidingWindowRateLimiterConfig(60, Duration.ofMinutes(1), false);
    
    assertEquals(1.0, testConfig.requestsPerSecond(), 0.001);
  }
}