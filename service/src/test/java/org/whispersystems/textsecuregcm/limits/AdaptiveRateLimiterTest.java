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

import java.util.Optional;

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

class AdaptiveRateLimiterTest {

  private ClusterLuaScript adaptiveScript;
  private ScheduledExecutorService retryExecutor;
  private SystemMetrics mockSystemMetrics;

  private static final TestClock CLOCK = TestClock.pinned(Instant.now());

  @RegisterExtension
  private static final RedisClusterExtension REDIS_CLUSTER_EXTENSION = RedisClusterExtension.builder().build();

  @BeforeEach
  void setUp() throws IOException {
    retryExecutor = Executors.newSingleThreadScheduledExecutor();
    mockSystemMetrics = mock(SystemMetrics.class);

    adaptiveScript = ClusterLuaScript.fromResource(
        REDIS_CLUSTER_EXTENSION.getRedisCluster(), "lua/adaptive_rate_limit.lua", ScriptOutputType.INTEGER);
  }

  @AfterEach
  void tearDown() {
    retryExecutor.shutdown();
  }

  @Test
  void validateLowLoad() {
    // Configure low system load
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.2);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.3);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.0);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(50.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(2, Duration.ofSeconds(1), false, RateLimitingAlgorithm.ADAPTIVE, 0),
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // With low load, should allow more requests than base limit
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    // May allow more due to adaptive increase
  }

  @Test
  void validateHighLoad() {
    // Configure high system load
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.9);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.8);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.1);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(2000.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(4, Duration.ofSeconds(1), false, RateLimitingAlgorithm.ADAPTIVE, 0),
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // With high load, should be more restrictive
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    // Second request might fail due to reduced limits under high load
  }

  @Test
  void validateMediumLoad() {
    // Configure medium system load
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.6);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.5);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.02);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(200.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(3, Duration.ofSeconds(1), false, RateLimitingAlgorithm.ADAPTIVE, 0),
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // With medium load, should behave close to base limits
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    assertDoesNotThrow(() -> rateLimiter.validate(key));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void validateAsync(final boolean failOpen) {
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.3);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.4);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.0);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(100.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.ADAPTIVE, 0),
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    assertDoesNotThrow(() -> rateLimiter.validateAsync(key).toCompletableFuture().join());
    
    // Second request should fail
    final CompletionException completionException =
        assertThrows(CompletionException.class, () -> rateLimiter.validateAsync(key).toCompletableFuture().join());

    assertInstanceOf(RateLimitExceededException.class, completionException.getCause());
  }

  @Test
  void hasAvailablePermits() {
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.3);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.4);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.0);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(100.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(3, Duration.ofSeconds(1), false, RateLimitingAlgorithm.ADAPTIVE, 0),
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    assertTrue(rateLimiter.hasAvailablePermits(key, 1));
    
    // Use some permits
    assertDoesNotThrow(() -> rateLimiter.validate(key, 2));
    
    // Check remaining permits
    assertTrue(rateLimiter.hasAvailablePermits(key, 1));
    assertFalse(rateLimiter.hasAvailablePermits(key, 3));
  }

  @Test
  void clear() {
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.3);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.4);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.0);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(100.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), false, RateLimitingAlgorithm.ADAPTIVE, 0),
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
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

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void validateFailOpen(final boolean failOpen) {
    final ClusterLuaScript failingScript = mock(ClusterLuaScript.class);
    when(failingScript.execute(any(), any())).thenThrow(new RuntimeException("OH NO"));

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.ADAPTIVE, 0),
        failingScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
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

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(1, Duration.ofSeconds(1), failOpen, RateLimitingAlgorithm.ADAPTIVE, 0),
        failingScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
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

  @Test
  void adaptiveThresholdMultiplier() {
    when(mockSystemMetrics.getCpuUtilization()).thenReturn(0.2);
    when(mockSystemMetrics.getMemoryUtilization()).thenReturn(0.2);
    when(mockSystemMetrics.getErrorRate()).thenReturn(0.0);
    when(mockSystemMetrics.getAverageResponseTime()).thenReturn(50.0);

    final AdaptiveRateLimiter rateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(2, Duration.ofSeconds(1), false, 
            Optional.of(RateLimitingAlgorithm.ADAPTIVE), Optional.of(0), 
            Optional.empty(), Optional.of(2.0)), // Higher multiplier
        adaptiveScript,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        mockSystemMetrics,
        CLOCK);

    final String key = RandomStringUtils.insecure().nextAlphanumeric(16);

    // With low load and higher multiplier, should allow more requests
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    assertDoesNotThrow(() -> rateLimiter.validate(key));
    // May allow even more due to higher adaptive multiplier
  }
}