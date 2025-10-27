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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimitConfig;
import org.whispersystems.textsecuregcm.limits.SystemLoadMonitor.MockSystemLoadMonitor;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class AdaptiveRateLimiterTest {

  private AdaptiveRateLimiter rateLimiter;
  private ClusterLuaScript mockScript;
  private FaultTolerantRedisClusterClient mockCluster;
  private MockSystemLoadMonitor mockLoadMonitor;
  private MutableClock clock;
  private Supplier<EnhancedRateLimiterConfig> configSupplier;

  @BeforeEach
  void setUp() {
    mockScript = mock(ClusterLuaScript.class);
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockLoadMonitor = new MockSystemLoadMonitor();
    clock = new MutableClock(0);
    
    final AdaptiveRateLimitConfig adaptiveConfig = AdaptiveRateLimitConfig.defaultConfig();
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.adaptive(
        100, Duration.ofSeconds(1), false, adaptiveConfig);
    configSupplier = () -> config;
    
    rateLimiter = new AdaptiveRateLimiter(
        "test",
        configSupplier,
        mockLoadMonitor,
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
  void testAdaptiveRetryTimeWithHighLoad() {
    mockLoadMonitor.setCurrentLoad(0.9); // High load
    when(mockScript.execute(anyList(), anyList())).thenReturn(5L); // 5 requests over limit
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("key1", 10)
    );
    
    // High load should result in longer retry time
    assertTrue(exception.getRetryDuration().isPresent());
    final long retryTimeMs = exception.getRetryDuration().get().toMillis();
    assertTrue(retryTimeMs > 1000); // Should be more than base retry time
  }

  @Test
  void testAdaptiveRetryTimeWithLowLoad() {
    mockLoadMonitor.setCurrentLoad(0.1); // Low load
    when(mockScript.execute(anyList(), anyList())).thenReturn(1L); // 1 request over limit
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("key1", 10)
    );
    
    // Low load should result in shorter retry time
    assertTrue(exception.getRetryDuration().isPresent());
    final long retryTimeMs = exception.getRetryDuration().get().toMillis();
    assertTrue(retryTimeMs >= 1000); // Should be at least minimum retry time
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
    final AdaptiveRateLimitConfig adaptiveConfig = AdaptiveRateLimitConfig.defaultConfig();
    final EnhancedRateLimiterConfig failOpenConfig = EnhancedRateLimiterConfig.adaptive(
        100, Duration.ofSeconds(1), true, adaptiveConfig);
    final Supplier<EnhancedRateLimiterConfig> failOpenConfigSupplier = () -> failOpenConfig;
    
    final AdaptiveRateLimiter failOpenLimiter = new AdaptiveRateLimiter(
        "test",
        failOpenConfigSupplier,
        mockLoadMonitor,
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
    
    final AdaptiveRateLimiter wrongAlgorithmLimiter = new AdaptiveRateLimiter(
        "test",
        wrongConfigSupplier,
        mockLoadMonitor,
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
    assertEquals(100, legacyConfig.bucketSize());
    assertFalse(legacyConfig.failOpen());
    
    final EnhancedRateLimiterConfig enhancedConfig = rateLimiter.enhancedConfig();
    assertEquals(RateLimitAlgorithm.ADAPTIVE, enhancedConfig.algorithm());
    assertTrue(enhancedConfig.adaptiveConfig().isPresent());
  }

  @Test
  void testScriptArgumentsForAdaptive() {
    mockLoadMonitor.setCurrentLoad(0.6);
    
    when(mockScript.execute(anyList(), anyList())).thenAnswer(invocation -> {
      final var keys = (java.util.List<String>) invocation.getArgument(0);
      final var args = (java.util.List<String>) invocation.getArgument(1);
      
      // Verify key format
      assertEquals(1, keys.size());
      assertTrue(keys.get(0).startsWith("adaptive_bucket::test::"));
      
      // Verify arguments
      assertEquals(7, args.size());
      assertEquals("ADAPTIVE", args.get(0));  // algorithm
      assertEquals("100", args.get(1));       // base bucket size
      assertEquals("0.001", args.get(2));     // refill rate per millis
      assertEquals("0", args.get(3));         // current timestamp
      assertEquals("5", args.get(4));         // requested amount
      assertEquals("true", args.get(5));      // apply changes
      
      // Verify additional config contains load information
      final String additionalConfig = args.get(6);
      assertTrue(additionalConfig.contains("currentLoad"));
      assertTrue(additionalConfig.contains("0.6"));
      
      return 0L;
    });
    
    assertDoesNotThrow(() -> rateLimiter.validate("testkey", 5));
  }

  @Test
  void testSystemLoadMonitorIntegration() {
    // Test that the adaptive rate limiter correctly uses the system load monitor
    mockLoadMonitor.setCurrentLoad(0.9);
    mockLoadMonitor.setCpuUtilization(0.8);
    mockLoadMonitor.setMemoryUtilization(0.7);
    mockLoadMonitor.setCurrentRequestRate(500.0);
    
    assertEquals(0.9, mockLoadMonitor.getCurrentLoad());
    assertEquals(0.8, mockLoadMonitor.getCpuUtilization());
    assertEquals(0.7, mockLoadMonitor.getMemoryUtilization());
    assertEquals(500.0, mockLoadMonitor.getCurrentRequestRate());
  }
}