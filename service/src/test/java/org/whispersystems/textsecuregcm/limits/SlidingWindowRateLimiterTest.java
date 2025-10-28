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
import java.util.concurrent.CompletableFuture;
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
  private ScheduledExecutorService mockExecutor;
  private MutableClock clock;
  private Supplier<RateLimiterConfig> configSupplier;

  @BeforeEach
  void setUp() {
    mockScript = mock(ClusterLuaScript.class);
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    
    final RateLimiterConfig config = new RateLimiterConfig(10, Duration.ofMinutes(1), false);
    configSupplier = () -> config;
    
    rateLimiter = new SlidingWindowRateLimiter(
        "test",
        configSupplier,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );
  }

  @Test
  void testValidateWithinLimit() throws RateLimitExceededException {
    // Mock script returns current request count of 5 (within limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(5L);
    
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
  }

  @Test
  void testValidateExceedsLimit() {
    // Mock script returns current request count of 15 (exceeds limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(15L);
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("test-key", 1)
    );
    
    assertTrue(exception.getRetryDuration().isPresent());
  }

  @Test
  void testValidateAsyncWithinLimit() {
    // Mock script returns current request count of 3 (within limit of 10)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(3L));
    
    final CompletableFuture<Void> result = rateLimiter.validateAsync("test-key", 1)
        .toCompletableFuture();
    
    assertDoesNotThrow(() -> result.join());
  }

  @Test
  void testValidateAsyncExceedsLimit() {
    // Mock script returns current request count of 12 (exceeds limit of 10)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(12L));
    
    final CompletableFuture<Void> result = rateLimiter.validateAsync("test-key", 1)
        .toCompletableFuture();
    
    assertThrows(RateLimitExceededException.class, () -> result.join());
  }

  @Test
  void testHasAvailablePermitsTrue() {
    // Mock script returns current request count of 7 (7 + 2 = 9, within limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(7L);
    
    assertTrue(rateLimiter.hasAvailablePermits("test-key", 2));
  }

  @Test
  void testHasAvailablePermitsFalse() {
    // Mock script returns current request count of 9 (9 + 2 = 11, exceeds limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(9L);
    
    assertFalse(rateLimiter.hasAvailablePermits("test-key", 2));
  }

  @Test
  void testHasAvailablePermitsAsyncTrue() {
    // Mock script returns current request count of 5 (5 + 3 = 8, within limit of 10)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(5L));
    
    final CompletableFuture<Boolean> result = rateLimiter.hasAvailablePermitsAsync("test-key", 3)
        .toCompletableFuture();
    
    assertTrue(result.join());
  }

  @Test
  void testHasAvailablePermitsAsyncFalse() {
    // Mock script returns current request count of 8 (8 + 3 = 11, exceeds limit of 10)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(8L));
    
    final CompletableFuture<Boolean> result = rateLimiter.hasAvailablePermitsAsync("test-key", 3)
        .toCompletableFuture();
    
    assertFalse(result.join());
  }

  @Test
  void testFailOpenBehavior() {
    // Create rate limiter with fail-open configuration
    final RateLimiterConfig failOpenConfig = new RateLimiterConfig(10, Duration.ofMinutes(1), true);
    final SlidingWindowRateLimiter failOpenLimiter = new SlidingWindowRateLimiter(
        "test-fail-open",
        () -> failOpenConfig,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );
    
    // Mock script throws an exception
    when(mockScript.execute(anyList(), anyList())).thenThrow(new RuntimeException("Redis error"));
    
    // Should not throw exception due to fail-open behavior
    assertDoesNotThrow(() -> failOpenLimiter.validate("test-key", 1));
    assertTrue(failOpenLimiter.hasAvailablePermits("test-key", 1));
  }

  @Test
  void testFailClosedBehavior() {
    // Default configuration is fail-closed
    when(mockScript.execute(anyList(), anyList())).thenThrow(new RuntimeException("Redis error"));
    
    // Should throw exception due to fail-closed behavior
    assertThrows(RuntimeException.class, () -> rateLimiter.validate("test-key", 1));
    assertThrows(RuntimeException.class, () -> rateLimiter.hasAvailablePermits("test-key", 1));
  }

  @Test
  void testRetryAfterCalculation() {
    // Mock script returns current request count of 15 (5 excess requests)
    when(mockScript.execute(anyList(), anyList())).thenReturn(15L);
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("test-key", 1)
    );
    
    assertTrue(exception.getRetryDuration().isPresent());
    final Duration retryAfter = exception.getRetryDuration().get();
    
    // Retry after should be reasonable (not negative, not too large)
    assertFalse(retryAfter.isNegative());
    assertTrue(retryAfter.toMillis() <= Duration.ofMinutes(1).toMillis());
  }

  @Test
  void testConfigurationAccess() {
    final RateLimiterConfig config = rateLimiter.config();
    assertEquals(10, config.bucketSize());
    assertEquals(Duration.ofMinutes(1), config.permitRegenerationDuration());
    assertFalse(config.failOpen());
  }

  @Test
  void testMultipleAmountValidation() throws RateLimitExceededException {
    // Mock script returns current request count of 7 (7 + 3 = 10, exactly at limit)
    when(mockScript.execute(anyList(), anyList())).thenReturn(7L);
    
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 3));
  }

  @Test
  void testMultipleAmountExceedsLimit() {
    // Mock script returns current request count of 8 (8 + 5 = 13, exceeds limit of 10)
    when(mockScript.execute(anyList(), anyList())).thenReturn(8L);
    
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 5));
  }
}