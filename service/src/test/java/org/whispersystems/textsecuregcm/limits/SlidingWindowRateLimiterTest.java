/*
 * Copyright 2023 Signal Messenger, LLC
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class SlidingWindowRateLimiterTest {

  private SlidingWindowRateLimiter rateLimiter;
  private ClusterLuaScript mockScript;
  private FaultTolerantRedisClusterClient mockCluster;
  private MutableClock clock;
  private Supplier<EnhancedRateLimiterConfig> configSupplier;

  @BeforeEach
  void setUp() {
    mockScript = mock(ClusterLuaScript.class);
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    clock = new MutableClock(0);
    
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.slidingWindow(
        10, Duration.ofMinutes(1), 10, false);
    configSupplier = () -> config;
    
    rateLimiter = new SlidingWindowRateLimiter(
        "test",
        configSupplier,
        mockScript,
        mockCluster,
        mock(ScheduledExecutorService.class),
        clock
    );
  }

  @Test
  void testValidateSuccess() {
    when(mockScript.execute(anyList(), anyList())).thenReturn(0L);
    
    assertDoesNotThrow(() -> rateLimiter.validate("key1", 5));
  }

  @Test
  void testValidateExceedsLimit() {
    when(mockScript.execute(anyList(), anyList())).thenReturn(3L); // 3 requests over limit
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("key1", 5)
    );
    
    assertTrue(exception.getRetryDuration().isPresent());
    assertTrue(exception.getRetryDuration().get().toMillis() >= 1000); // At least 1 second
  }

  @Test
  void testHasAvailablePermits() {
    when(mockScript.execute(anyList(), anyList())).thenReturn(0L);
    assertTrue(rateLimiter.hasAvailablePermits("key1", 5));
    
    when(mockScript.execute(anyList(), anyList())).thenReturn(2L);
    assertFalse(rateLimiter.hasAvailablePermits("key1", 5));
  }

  @Test
  void testFailOpen() {
    final EnhancedRateLimiterConfig failOpenConfig = EnhancedRateLimiterConfig.slidingWindow(
        10, Duration.ofMinutes(1), 10, true);
    final Supplier<EnhancedRateLimiterConfig> failOpenConfigSupplier = () -> failOpenConfig;
    
    final SlidingWindowRateLimiter failOpenLimiter = new SlidingWindowRateLimiter(
        "test",
        failOpenConfigSupplier,
        mockScript,
        mockCluster,
        mock(ScheduledExecutorService.class),
        clock
    );
    
    when(mockScript.execute(anyList(), anyList())).thenThrow(new RuntimeException("Redis error"));
    
    // Should not throw exception when fail-open is enabled
    assertDoesNotThrow(() -> failOpenLimiter.validate("key1", 5));
    assertTrue(failOpenLimiter.hasAvailablePermits("key1", 5));
  }

  @Test
  void testFailClosed() {
    when(mockScript.execute(anyList(), anyList())).thenThrow(new RuntimeException("Redis error"));
    
    // Should throw exception when fail-open is disabled (default)
    assertThrows(RuntimeException.class, () -> rateLimiter.validate("key1", 5));
    assertThrows(RuntimeException.class, () -> rateLimiter.hasAvailablePermits("key1", 5));
  }

  @Test
  void testWrongAlgorithmThrowsException() {
    final EnhancedRateLimiterConfig tokenBucketConfig = EnhancedRateLimiterConfig.tokenBucket(
        10, Duration.ofSeconds(1), false);
    final Supplier<EnhancedRateLimiterConfig> wrongConfigSupplier = () -> tokenBucketConfig;
    
    final SlidingWindowRateLimiter wrongAlgorithmLimiter = new SlidingWindowRateLimiter(
        "test",
        wrongConfigSupplier,
        mockScript,
        mockCluster,
        mock(ScheduledExecutorService.class),
        clock
    );
    
    assertThrows(IllegalStateException.class, 
        () -> wrongAlgorithmLimiter.validate("key1", 5));
    assertThrows(IllegalStateException.class, 
        () -> wrongAlgorithmLimiter.hasAvailablePermits("key1", 5));
  }

  @Test
  void testConfigAccess() {
    final RateLimiterConfig legacyConfig = rateLimiter.config();
    assertEquals(10, legacyConfig.bucketSize());
    assertFalse(legacyConfig.failOpen());
    
    final EnhancedRateLimiterConfig enhancedConfig = rateLimiter.enhancedConfig();
    assertEquals(RateLimitAlgorithm.SLIDING_WINDOW, enhancedConfig.algorithm());
    assertEquals(Duration.ofMinutes(1), enhancedConfig.windowSize().get());
    assertEquals(10, enhancedConfig.windowPrecision().get().intValue());
  }

  @Test
  void testScriptArgumentsForSlidingWindow() {
    when(mockScript.execute(anyList(), anyList())).thenAnswer(invocation -> {
      final var keys = (java.util.List<String>) invocation.getArgument(0);
      final var args = (java.util.List<String>) invocation.getArgument(1);
      
      // Verify key format
      assertEquals(1, keys.size());
      assertTrue(keys.get(0).startsWith("sliding_window::test::"));
      
      // Verify arguments
      assertEquals(6, args.size());
      assertEquals("10", args.get(0));        // max requests
      assertEquals("60000", args.get(1));     // window size in ms (1 minute)
      assertEquals("0", args.get(2));         // current timestamp
      assertEquals("5", args.get(3));         // requested amount
      assertEquals("true", args.get(4));      // apply changes
      assertEquals("10", args.get(5));        // window precision
      
      return 0L;
    });
    
    assertDoesNotThrow(() -> rateLimiter.validate("testkey", 5));
  }
}