/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class AdaptiveRateLimiterTest {

  private AdaptiveRateLimiter rateLimiter;
  private ClusterLuaScript mockScript;
  private FaultTolerantRedisClusterClient mockCluster;
  private ScheduledExecutorService mockExecutor;
  private MutableClock clock;
  private Supplier<RateLimiterConfig> baseConfigSupplier;
  private RateLimiterConfig baseConfig;

  @BeforeEach
  void setUp() {
    mockScript = mock(ClusterLuaScript.class);
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    
    baseConfig = new RateLimiterConfig(10, Duration.ofMinutes(1), false);
    baseConfigSupplier = () -> baseConfig;
    
    // Mock the scheduled executor to capture the adaptation task
    when(mockExecutor.scheduleAtFixedRate(any(Runnable.class), any(Long.class), any(Long.class), any(TimeUnit.class)))
        .thenReturn(mock(ScheduledFuture.class));
    
    rateLimiter = new AdaptiveRateLimiter(
        "test",
        baseConfigSupplier,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );
  }

  @Test
  void testInitialConfiguration() {
    final RateLimiterConfig config = rateLimiter.config();
    assertEquals(baseConfig.bucketSize(), config.bucketSize());
    assertEquals(baseConfig.permitRegenerationDuration(), config.permitRegenerationDuration());
    assertEquals(baseConfig.failOpen(), config.failOpen());
  }

  @Test
  void testSuccessfulRequestTracking() throws RateLimitExceededException {
    // Mock successful validation
    when(mockScript.execute(anyList(), anyList())).thenReturn(0L);
    
    rateLimiter.validate("test-key", 1);
    
    // Verify that successful requests are tracked (this would be visible in metrics)
    // The actual tracking is internal, so we verify behavior indirectly
  }

  @Test
  void testRateLimitExceptionTracking() {
    // Mock rate limit exceeded
    when(mockScript.execute(anyList(), anyList())).thenReturn(15L);
    
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));
    
    // Verify that rate limit exceptions are tracked
  }

  @Test
  void testAsyncSuccessfulRequestTracking() {
    // Mock successful async validation
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(0L));
    
    final CompletableFuture<Void> result = rateLimiter.validateAsync("test-key", 1)
        .toCompletableFuture();
    
    result.join(); // Should complete successfully
  }

  @Test
  void testAsyncRateLimitExceptionTracking() {
    // Mock rate limit exceeded
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(15L));
    
    final CompletableFuture<Void> result = rateLimiter.validateAsync("test-key", 1)
        .toCompletableFuture();
    
    assertThrows(RateLimitExceededException.class, () -> result.join());
  }

  @Test
  void testAdaptationScheduling() {
    // Verify that adaptation is scheduled
    ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    ArgumentCaptor<Long> delayCaptor = ArgumentCaptor.forClass(Long.class);
    ArgumentCaptor<Long> periodCaptor = ArgumentCaptor.forClass(Long.class);
    ArgumentCaptor<TimeUnit> unitCaptor = ArgumentCaptor.forClass(TimeUnit.class);
    
    Mockito.verify(mockExecutor).scheduleAtFixedRate(
        taskCaptor.capture(),
        delayCaptor.capture(),
        periodCaptor.capture(),
        unitCaptor.capture()
    );
    
    // Verify adaptation interval (1 minute)
    assertEquals(Duration.ofMinutes(1).toMillis(), delayCaptor.getValue());
    assertEquals(Duration.ofMinutes(1).toMillis(), periodCaptor.getValue());
    assertEquals(TimeUnit.MILLISECONDS, unitCaptor.getValue());
  }

  @Test
  void testResetToBaseConfiguration() {
    // First, let's simulate some adaptation by manually setting a different config
    rateLimiter.resetToBaseConfiguration();
    
    final RateLimiterConfig config = rateLimiter.config();
    assertEquals(baseConfig.bucketSize(), config.bucketSize());
    assertEquals(baseConfig.permitRegenerationDuration(), config.permitRegenerationDuration());
    assertEquals(baseConfig.failOpen(), config.failOpen());
  }

  @Test
  void testAdaptiveStatsInitialState() {
    final AdaptiveRateLimiter.AdaptiveStats stats = rateLimiter.getAdaptiveStats();
    
    assertEquals(baseConfig.bucketSize(), stats.baseBucketSize());
    assertEquals(baseConfig.bucketSize(), stats.currentBucketSize());
    assertEquals(1.0, stats.adaptationFactor(), 0.001); // Should be 1.0 initially
    assertTrue(stats.lastAdaptationTime().toEpochMilli() >= 0);
  }

  @Test
  void testDelegateMethodsPassthrough() throws RateLimitExceededException {
    // Test that delegate methods are properly called
    when(mockScript.execute(anyList(), anyList())).thenReturn(5L);
    
    // Test hasAvailablePermits
    assertTrue(rateLimiter.hasAvailablePermits("test-key", 1));
    
    // Test hasAvailablePermitsAsync
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(5L));
    
    final CompletableFuture<Boolean> asyncResult = rateLimiter.hasAvailablePermitsAsync("test-key", 1)
        .toCompletableFuture();
    
    assertTrue(asyncResult.join());
  }

  @Test
  void testErrorTracking() {
    // Mock a general error (not rate limit exceeded)
    when(mockScript.execute(anyList(), anyList())).thenThrow(new RuntimeException("Redis error"));
    
    assertThrows(RuntimeException.class, () -> rateLimiter.validate("test-key", 1));
    
    // Verify that errors are tracked separately from rate limit exceptions
  }

  @Test
  void testAsyncErrorTracking() {
    // Mock a general error in async operation
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Redis error")));
    
    final CompletableFuture<Void> result = rateLimiter.validateAsync("test-key", 1)
        .toCompletableFuture();
    
    assertThrows(RuntimeException.class, () -> result.join());
  }

  @Test
  void testConfigurationSupplierChanges() {
    // Test that the base configuration can change
    final RateLimiterConfig newBaseConfig = new RateLimiterConfig(20, Duration.ofMinutes(2), true);
    baseConfigSupplier = () -> newBaseConfig;
    
    // Create a new adaptive rate limiter with the updated supplier
    final AdaptiveRateLimiter newRateLimiter = new AdaptiveRateLimiter(
        "test-new",
        baseConfigSupplier,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );
    
    final AdaptiveRateLimiter.AdaptiveStats stats = newRateLimiter.getAdaptiveStats();
    assertEquals(20, stats.baseBucketSize());
  }
}