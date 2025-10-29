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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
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

class FixedWindowRateLimiterTest {

  private ClusterLuaScript fixedWindowScript;
  private ScheduledExecutorService retryExecutor;

  private static final TestClock CLOCK = TestClock.pinned(Instant.now());

  @RegisterExtension
  private static final RedisClusterExtension REDIS_CLUSTER_EXTENSION = RedisClusterExtension.builder().build();

  @BeforeEach
  void setUp() throws IOException {
    retryExecutor = Executors.newSingleThreadScheduledExecutor();

    fixedWindowScript = ClusterLuaScript.fromResource(
        REDIS_CLUSTER_EXTENSION.getRedisCluster(), "lua/fixed_window_rate_limit.lua", ScriptOutputType.INTEGER);
  }

  @AfterEach
  void tearDown() {
    retryExecutor.shutdown();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void validate(final boolean failOpen) {
    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(2, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.FIXED_WINDOW),
        fixedWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // First request should succeed
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    
    // Second request should succeed
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    
    // Third request should fail (exceeds limit of 2)
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));
  }

  @Test
  void validateFixedWindow() {
    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(3, Duration.ofSeconds(2), false, RateLimitingAlgorithm.FIXED_WINDOW),
        fixedWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use up the limit
    assertDoesNotThrow(() -> rateLimiter.validate(key, 3));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));

    // Move forward 1 second (still in same window)
    CLOCK.pin(CLOCK.instant().plus(Duration.ofSeconds(1)));
    
    // Should still be rate limited
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));

    // Move forward to next window (2+ seconds total)
    CLOCK.pin(CLOCK.instant().plus(Duration.ofSeconds(1100, 0)));
    
    // Should now be allowed (new window)
    assertDoesNotThrow(() -> rateLimiter.validate(key));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void validateAsync(final boolean failOpen) {
    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.FIXED_WINDOW),
        fixedWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    assertDoesNotThrow(() -> rateLimiter.validateAsync(key).toCompletableFuture().join());
    final CompletionException completionException =
        assertThrows(CompletionException.class, () -> rateLimiter.validateAsync(key).toCompletableFuture().join());

    assertInstanceOf(RateLimitExceededException.class, completionException.getCause());
  }

  @Test
  void hasAvailablePermits() {
    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(3, Duration.ofSeconds(1), false, RateLimitingAlgorithm.FIXED_WINDOW),
        fixedWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    assertTrue(rateLimiter.hasAvailablePermits(key, 3));
    assertTrue(rateLimiter.hasAvailablePermits(key, 2));
    assertFalse(rateLimiter.hasAvailablePermits(key, 4));

    // Use 2 permits
    assertDoesNotThrow(() -> rateLimiter.validate(key, 2));
    
    assertTrue(rateLimiter.hasAvailablePermits(key, 1));
    assertFalse(rateLimiter.hasAvailablePermits(key, 2));
  }

  @Test
  void clear() {
    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), false, RateLimitingAlgorithm.FIXED_WINDOW),
        fixedWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use up the limit
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));

    // Clear the rate limiter
    rateLimiter.clear(key);

    // Should now be allowed
    assertDoesNotThrow(() -> rateLimiter.validate(key));
  }

  @Test
  void windowBoundaryBehavior() {
    // Test the "burst at boundary" behavior of fixed windows
    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(2, Duration.ofSeconds(1), false, RateLimitingAlgorithm.FIXED_WINDOW),
        fixedWindowScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // Use up limit in current window
    assertDoesNotThrow(() -> rateLimiter.validate(key, 2));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));

    // Move to next window boundary
    CLOCK.pin(CLOCK.instant().plus(Duration.ofSeconds(1)));

    // Should immediately have full limit available (fixed window behavior)
    assertDoesNotThrow(() -> rateLimiter.validate(key, 2));
    assertThrows(RateLimitExceededException.class, () -> rateLimiter.validate(key));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void validateFailOpen(final boolean failOpen) {
    final ClusterLuaScript failingScript = mock(ClusterLuaScript.class);
    when(failingScript.execute(any(), any())).thenThrow(new RuntimeException("OH NO"));

    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.FIXED_WINDOW),
        failingScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    if (failOpen) {
      assertDoesNotThrow(() -> rateLimiter.validate(key));
    } else {
      assertThrows(RuntimeException.class, () -> rateLimiter.validate(key));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void validateFailOpenAsync(final boolean failOpen) {
    final ClusterLuaScript failingScript = mock(ClusterLuaScript.class);
    when(failingScript.executeAsync(any(), any())).thenReturn(CompletableFuture.failedFuture(new RuntimeException("OH NO")));

    final FixedWindowRateLimiter rateLimiter = new FixedWindowRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.FIXED_WINDOW),
        failingScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    if (failOpen) {
      assertDoesNotThrow(() -> rateLimiter.validateAsync(key).toCompletableFuture().join());
    } else {
      final CompletionException completionException =
          assertThrows(CompletionException.class, () -> rateLimiter.validateAsync(key).toCompletableFuture().join());

      assertInstanceOf(RuntimeException.class, completionException.getCause());
    }
  }
}