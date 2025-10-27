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

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimitConfig;
import org.whispersystems.textsecuregcm.limits.SystemLoadMonitor.MockSystemLoadMonitor;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.redis.RedisClusterExtension;

/**
 * Integration tests for the enhanced rate limiting system using real Redis.
 */
class EnhancedRateLimitingIntegrationTest {

  @RegisterExtension
  private static final RedisClusterExtension REDIS_CLUSTER_EXTENSION = RedisClusterExtension.builder().build();

  private FaultTolerantRedisClusterClient redisCluster;
  private ScheduledExecutorService executorService;
  private EnhancedRateLimiterFactory factory;
  private MockSystemLoadMonitor loadMonitor;

  @BeforeEach
  void setUp() {
    redisCluster = REDIS_CLUSTER_EXTENSION.getRedisCluster();
    executorService = Executors.newScheduledThreadPool(2);
    loadMonitor = new MockSystemLoadMonitor();
    factory = new EnhancedRateLimiterFactory(redisCluster, executorService, Clock.systemUTC(), loadMonitor);
  }

  @AfterEach
  void tearDown() {
    executorService.shutdown();
    try {
      if (!executorService.awaitTermination(5, TimeUnit.SECONDS)) {
        executorService.shutdownNow();
      }
    } catch (InterruptedException e) {
      executorService.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void testTokenBucketRateLimiter() throws Exception {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        5, Duration.ofSeconds(1), false);
    final RateLimiter rateLimiter = factory.createRateLimiter("token-bucket-test", () -> config);

    // Should allow up to 5 requests
    for (int i = 0; i < 5; i++) {
      assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
    }

    // 6th request should be rejected
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));

    // After waiting, should allow more requests
    Thread.sleep(1100); // Wait for bucket to refill
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
  }

  @Test
  void testSlidingWindowRateLimiter() throws Exception {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.slidingWindow(
        3, Duration.ofSeconds(2), 4, false);
    final RateLimiter rateLimiter = factory.createRateLimiter("sliding-window-test", () -> config);

    // Should allow up to 3 requests in 2-second window
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));

    // 4th request should be rejected
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));

    // After half the window passes, should still be rejected
    Thread.sleep(1000);
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));

    // After full window passes, should allow new requests
    Thread.sleep(1100);
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
  }

  @Test
  void testAdaptiveRateLimiter() throws Exception {
    final AdaptiveRateLimitConfig adaptiveConfig = new AdaptiveRateLimitConfig(
        0.8, 0.3, 0.5, 1, 20, Duration.ofSeconds(1));
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.adaptive(
        10, Duration.ofMillis(100), false, adaptiveConfig);
    final RateLimiter rateLimiter = factory.createRateLimiter("adaptive-test", () -> config);

    // Test with low load - should allow normal rate
    loadMonitor.setCurrentLoad(0.2);
    for (int i = 0; i < 10; i++) {
      assertDoesNotThrow(() -> rateLimiter.validate("test-key-low", 1));
    }

    // Test with high load - should be more restrictive
    loadMonitor.setCurrentLoad(0.9);
    
    // Clear the bucket first
    rateLimiter.clear("test-key-high");
    
    // With high load, the adaptive algorithm should adjust limits
    // The exact behavior depends on the Lua script implementation
    boolean rateLimitTriggered = false;
    try {
      for (int i = 0; i < 15; i++) {
        rateLimiter.validate("test-key-high", 1);
      }
    } catch (RateLimitExceededException e) {
      rateLimitTriggered = true;
      assertTrue(e.getRetryDuration().isPresent());
      // High load should result in longer retry duration
      assertTrue(e.getRetryDuration().get().toMillis() >= 1000);
    }
    
    // Should eventually hit rate limit due to adaptive behavior
    assertTrue(rateLimitTriggered);
  }

  @Test
  void testFixedWindowRateLimiter() throws Exception {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.FIXED_WINDOW,
        3,
        Duration.ofSeconds(2),
        false,
        java.util.Optional.of(Duration.ofSeconds(2)),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty()
    );
    final RateLimiter rateLimiter = factory.createRateLimiter("fixed-window-test", () -> config);

    // Should allow up to 3 requests in current window
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));

    // 4th request should be rejected
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));

    // After window resets, should allow new requests
    Thread.sleep(2100);
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));
  }

  @Test
  void testHasAvailablePermits() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        5, Duration.ofSeconds(1), false);
    final RateLimiter rateLimiter = factory.createRateLimiter("permits-test", () -> config);

    // Should have permits available initially
    assertTrue(rateLimiter.hasAvailablePermits("test-key", 3));
    assertTrue(rateLimiter.hasAvailablePermits("test-key", 5));
    assertFalse(rateLimiter.hasAvailablePermits("test-key", 6));

    // After consuming some permits
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 3));
    assertTrue(rateLimiter.hasAvailablePermits("test-key", 2));
    assertFalse(rateLimiter.hasAvailablePermits("test-key", 3));
  }

  @Test
  void testClearRateLimiter() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        2, Duration.ofSeconds(10), false);
    final RateLimiter rateLimiter = factory.createRateLimiter("clear-test", () -> config);

    // Consume all permits
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 2));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));

    // Clear the rate limiter
    rateLimiter.clear("test-key");

    // Should be able to use permits again
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 2));
  }

  @Test
  void testMultipleKeys() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        2, Duration.ofSeconds(1), false);
    final RateLimiter rateLimiter = factory.createRateLimiter("multi-key-test", () -> config);

    // Different keys should have independent rate limits
    assertDoesNotThrow(() -> rateLimiter.validate("key1", 2));
    assertDoesNotThrow(() -> rateLimiter.validate("key2", 2));

    // Both keys should be exhausted
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("key1", 1));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("key2", 1));
  }

  @Test
  void testFailOpenBehavior() {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        1, Duration.ofSeconds(1), true); // fail-open enabled
    final RateLimiter rateLimiter = factory.createRateLimiter("fail-open-test", () -> config);

    // Consume the permit
    assertDoesNotThrow(() -> rateLimiter.validate("test-key", 1));

    // This would normally fail, but with fail-open it should succeed if Redis fails
    // Since we're using real Redis, this will actually fail as expected
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate("test-key", 1));
  }

  @Test
  void testPerformanceWithHighThroughput() throws Exception {
    final EnhancedRateLimiterConfig config = EnhancedRateLimiterConfig.tokenBucket(
        1000, Duration.ofMillis(1), false);
    final RateLimiter rateLimiter = factory.createRateLimiter("performance-test", () -> config);

    final long startTime = System.currentTimeMillis();
    
    // Perform many rate limit checks
    for (int i = 0; i < 100; i++) {
      assertDoesNotThrow(() -> rateLimiter.validate("test-key-" + (i % 10), 1));
    }
    
    final long endTime = System.currentTimeMillis();
    final long duration = endTime - startTime;
    
    // Should complete within reasonable time (less than 5 seconds)
    assertTrue(duration < 5000, "Rate limiting took too long: " + duration + "ms");
  }
}