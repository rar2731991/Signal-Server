/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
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
  private FaultTolerantRedisClusterClient mockCluster;
  private ScheduledExecutorService mockExecutor;
  private MutableClock clock;
  private SlidingWindowRateLimiter rateLimiter;

  @BeforeEach
  void setUp() {
    mockScript = mock(ClusterLuaScript.class);
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        10, // bucket size
        Duration.ofSeconds(1), // permit regeneration
        Duration.ofMinutes(1), // window size
        false // fail open
    );

    rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> config,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );
  }

  @Test
  void testSuccessfulValidation() throws RateLimitExceededException {
    // Mock script returns 0 (no rejection)
    when(mockScript.execute(anyList(), anyList())).thenReturn(0L);

    assertDoesNotThrow(() -> rateLimiter.validate("key1", 5));
  }

  @Test
  void testRateLimitExceeded() {
    // Mock script returns 3 (3 requests rejected)
    when(mockScript.execute(anyList(), anyList())).thenReturn(3L);

    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("key1", 5)
    );

    assertTrue(exception.getRetryDuration().isPresent());
    assertTrue(exception.getRetryDuration().get().toMillis() > 0);
  }

  @Test
  void testAsyncValidation() {
    // Mock script returns 0 (no rejection)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(0L));

    final CompletableFuture<Void> result = rateLimiter.validateAsync("key1", 3)
        .toCompletableFuture();

    assertDoesNotThrow(() -> result.get());
  }

  @Test
  void testAsyncValidationWithRateLimit() {
    // Mock script returns 2 (2 requests rejected)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(2L));

    final CompletableFuture<Void> result = rateLimiter.validateAsync("key1", 5)
        .toCompletableFuture();

    assertThrows(Exception.class, () -> result.get());
  }

  @Test
  void testHasAvailablePermits() {
    // Mock script returns 0 (permits available)
    when(mockScript.execute(anyList(), anyList())).thenReturn(0L);

    assertTrue(rateLimiter.hasAvailablePermits("key1", 3));

    // Mock script returns 1 (not enough permits)
    when(mockScript.execute(anyList(), anyList())).thenReturn(1L);

    assertFalse(rateLimiter.hasAvailablePermits("key1", 3));
  }

  @Test
  void testHasAvailablePermitsAsync() {
    // Mock script returns 0 (permits available)
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(0L));

    final CompletableFuture<Boolean> result = rateLimiter.hasAvailablePermitsAsync("key1", 3)
        .toCompletableFuture();

    assertDoesNotThrow(() -> assertTrue(result.get()));
  }

  @Test
  void testFailOpen() throws RateLimitExceededException {
    // Create fail-open rate limiter
    final EnhancedRateLimiterConfig failOpenConfig = new EnhancedRateLimiterConfig(
        10,
        Duration.ofSeconds(1),
        Duration.ofMinutes(1),
        true // fail open
    );

    final SlidingWindowRateLimiter failOpenLimiter = new SlidingWindowRateLimiter(
        "test-fail-open",
        () -> failOpenConfig,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );

    // Mock script throws exception
    when(mockScript.execute(anyList(), anyList())).thenThrow(new RuntimeException("Redis error"));

    // Should not throw exception due to fail-open behavior
    assertDoesNotThrow(() -> failOpenLimiter.validate("key1", 5));
  }

  @Test
  void testRetryAfterCalculation() {
    // Mock script returns 5 (5 requests rejected)
    when(mockScript.execute(anyList(), anyList())).thenReturn(5L);

    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> rateLimiter.validate("key1", 10)
    );

    assertTrue(exception.getRetryDuration().isPresent());
    final Duration retryAfter = exception.getRetryDuration().get();
    
    // For sliding window with 10 requests per minute (60000ms),
    // 5 rejected requests should require waiting for about 30 seconds
    assertTrue(retryAfter.toMillis() > 0);
    assertTrue(retryAfter.toMillis() <= 60000); // Should not exceed window size
  }

  @Test
  void testConfigAccess() {
    final RateLimiterConfig legacyConfig = rateLimiter.config();
    assertEquals(10, legacyConfig.bucketSize());
    assertEquals(Duration.ofSeconds(1), legacyConfig.permitRegenerationDuration());
    assertFalse(legacyConfig.failOpen());

    final EnhancedRateLimiterConfig enhancedConfig = rateLimiter.enhancedConfig();
    assertEquals(RateLimiterType.SLIDING_WINDOW, enhancedConfig.type());
    assertEquals(Optional.of(Duration.ofMinutes(1)), enhancedConfig.windowSize());
  }
}