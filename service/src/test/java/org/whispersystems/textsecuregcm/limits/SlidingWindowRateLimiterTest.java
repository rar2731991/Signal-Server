/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.lettuce.core.ScriptOutputType;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.RedisClusterExtension;
import org.whispersystems.textsecuregcm.util.TestClock;

class SlidingWindowRateLimiterTest {

  private ClusterLuaScript slidingWindowScript;
  private ScheduledExecutorService retryExecutor;
  private RateLimitingMetrics rateLimitingMetrics;

  private static final TestClock CLOCK = TestClock.pinned(Instant.now());

  @RegisterExtension
  private static final RedisClusterExtension REDIS_CLUSTER_EXTENSION = RedisClusterExtension.builder().build();

  @BeforeEach
  void setUp() throws IOException {
    retryExecutor = Executors.newSingleThreadScheduledExecutor();
    rateLimitingMetrics = new RateLimitingMetrics();

    slidingWindowScript = ClusterLuaScript.fromResource(
        REDIS_CLUSTER_EXTENSION.getRedisCluster(), "lua/sliding_window_rate_limit.lua", ScriptOutputType.INTEGER);
  }

  @AfterEach
  void tearDown() {
    retryExecutor.shutdown();
  }

  @Test
  void testBasicSlidingWindow() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(5, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Should allow 5 requests
    for (int i = 0; i < 5; i++) {
      assertDoesNotThrow(() -> rateLimiter.validate(key));
    }

    // 6th request should be denied
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));
  }

  @Test
  void testSlidingWindowTimeProgression() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(3, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use all 3 requests
    for (int i = 0; i < 3; i++) {
      assertDoesNotThrow(() -> rateLimiter.validate(key));
    }

    // Should be denied
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));

    // Move time forward by 30 seconds (half the window)
    CLOCK.pin(CLOCK.instant().plus(Duration.ofSeconds(30)));

    // Should still be denied (requests still in window)
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));

    // Move time forward by another 31 seconds (past the window)
    CLOCK.pin(CLOCK.instant().plus(Duration.ofSeconds(31)));

    // Should now be allowed (old requests expired)
    assertDoesNotThrow(() -> rateLimiter.validate(key));
  }

  @Test
  void testMultiplePermits() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(10, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Request 5 permits
    assertDoesNotThrow(() -> rateLimiter.validate(key, 5));

    // Request another 5 permits (should work)
    assertDoesNotThrow(() -> rateLimiter.validate(key, 5));

    // Request 1 more permit (should fail)
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key, 1));
  }

  @Test
  void testHasAvailablePermits() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(5, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Should have permits available
    assertTrue(rateLimiter.hasAvailablePermits(key, 5));
    assertTrue(rateLimiter.hasAvailablePermits(key, 3));

    // Use 3 permits
    assertDoesNotThrow(() -> rateLimiter.validate(key, 3));

    // Should have 2 permits left
    assertTrue(rateLimiter.hasAvailablePermits(key, 2));
    assertFalse(rateLimiter.hasAvailablePermits(key, 3));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void testFailOpen(final boolean failOpen) {
    final ClusterLuaScript failingScript = mock(ClusterLuaScript.class);
    when(failingScript.execute(any(), any())).thenThrow(new RuntimeException("Redis failure"));

    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(5, Duration.ofMinutes(1), failOpen),
        failingScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    if (failOpen) {
      assertDoesNotThrow(() -> rateLimiter.validate(key));
    } else {
      assertThrows(RuntimeException.class, () -> rateLimiter.validate(key));
    }
  }

  @Test
  void testAsyncValidation() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(2, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // First two requests should succeed
    assertDoesNotThrow(() -> rateLimiter.validateAsync(key).toCompletableFuture().join());
    assertDoesNotThrow(() -> rateLimiter.validateAsync(key).toCompletableFuture().join());

    // Third request should fail
    final CompletionException exception = assertThrows(CompletionException.class,
        () -> rateLimiter.validateAsync(key).toCompletableFuture().join());
    assertInstanceOf(RateLimitExceededException.class, exception.getCause());
  }

  @Test
  void testConfigurationChange() {
    final AtomicReference<SlidingWindowRateLimiterConfig> config = new AtomicReference<>(
        new SlidingWindowRateLimiterConfig(5, Duration.ofMinutes(1), false));

    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        config::get,
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use 3 permits with initial config (5 max)
    assertDoesNotThrow(() -> rateLimiter.validate(key, 3));

    // Change config to allow only 2 permits
    config.set(new SlidingWindowRateLimiterConfig(2, Duration.ofMinutes(1), false));

    // Should now be denied (already used 3, limit is now 2)
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key, 1));
  }

  @Test
  void testClear() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(2, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use all permits
    assertDoesNotThrow(() -> rateLimiter.validate(key, 2));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key, 1));

    // Clear the rate limiter
    rateLimiter.clear(key);

    // Should now be allowed again
    assertDoesNotThrow(() -> rateLimiter.validate(key, 2));
  }

  @Test
  void testDifferentKeys() {
    final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
        "test",
        () -> new SlidingWindowRateLimiterConfig(2, Duration.ofMinutes(1), false),
        slidingWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK,
        rateLimitingMetrics);

    final String key1 = RandomStringUtils.insecure().nextAlphanumeric(16);
    final String key2 = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use all permits for key1
    assertDoesNotThrow(() -> rateLimiter.validate(key1, 2));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key1, 1));

    // key2 should still have permits available
    assertDoesNotThrow(() -> rateLimiter.validate(key2, 2));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key2, 1));
  }
}