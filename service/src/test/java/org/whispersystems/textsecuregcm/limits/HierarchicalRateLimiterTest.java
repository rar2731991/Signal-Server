/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.limits.HierarchicalRateLimiter.KeyExtractors;
import org.whispersystems.textsecuregcm.limits.HierarchicalRateLimiter.RateLimiterLevel;

class HierarchicalRateLimiterTest {

  private RateLimitingMetrics rateLimitingMetrics;

  @BeforeEach
  void setUp() {
    rateLimitingMetrics = new RateLimitingMetrics();
  }

  @Test
  void testSingleLevel() throws RateLimitExceededException {
    final RateLimiter mockRateLimiter = mock(RateLimiter.class);
    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(new RateLimiterLevel("user", mockRateLimiter, KeyExtractors.identity())),
        rateLimitingMetrics);

    hierarchicalRateLimiter.validate("testKey", 5);

    verify(mockRateLimiter).validate("testKey", 5);
  }

  @Test
  void testMultipleLevelsAllPass() throws RateLimitExceededException {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);
    final RateLimiter globalLimiter = mock(RateLimiter.class);

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress()),
            new RateLimiterLevel("global", globalLimiter, KeyExtractors.constant("global"))
        ),
        rateLimitingMetrics);

    hierarchicalRateLimiter.validate("user123::192.168.1.1", 3);

    verify(userLimiter).validate("user123", 3);
    verify(ipLimiter).validate("192.168.1.1", 3);
    verify(globalLimiter).validate("global", 3);
  }

  @Test
  void testFirstLevelFails() throws RateLimitExceededException {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(userLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(1)));

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    final RateLimitExceededException exception = assertThrows(RateLimitExceededException.class,
        () -> hierarchicalRateLimiter.validate("user123::192.168.1.1", 3));

    assertEquals(Duration.ofMinutes(1), exception.getRetryDuration());
    verify(userLimiter).validate("user123", 3);
    verify(ipLimiter).validate("192.168.1.1", 3);
  }

  @Test
  void testSecondLevelFails() throws RateLimitExceededException {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(ipLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(2)));

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    final RateLimitExceededException exception = assertThrows(RateLimitExceededException.class,
        () -> hierarchicalRateLimiter.validate("user123::192.168.1.1", 3));

    assertEquals(Duration.ofMinutes(2), exception.getRetryDuration());
    verify(userLimiter).validate("user123", 3);
    verify(ipLimiter).validate("192.168.1.1", 3);
  }

  @Test
  void testMultipleLevelsFail_ShortestRetryDuration() throws RateLimitExceededException {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(userLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(5)));
    when(ipLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(2)));

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    final RateLimitExceededException exception = assertThrows(RateLimitExceededException.class,
        () -> hierarchicalRateLimiter.validate("user123::192.168.1.1", 3));

    // Should return the shortest retry duration
    assertEquals(Duration.ofMinutes(2), exception.getRetryDuration());
  }

  @Test
  void testAsyncValidation() {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(userLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(ipLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    assertDoesNotThrow(() -> hierarchicalRateLimiter.validateAsync("user123::192.168.1.1", 3)
        .toCompletableFuture().join());

    verify(userLimiter).validateAsync("user123", 3);
    verify(ipLimiter).validateAsync("192.168.1.1", 3);
  }

  @Test
  void testAsyncValidationFailure() {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(userLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(ipLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.failedFuture(new RateLimitExceededException(Duration.ofMinutes(3))));

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    final CompletionException exception = assertThrows(CompletionException.class,
        () -> hierarchicalRateLimiter.validateAsync("user123::192.168.1.1", 3)
            .toCompletableFuture().join());

    assertInstanceOf(RateLimitExceededException.class, exception.getCause());
    assertEquals(Duration.ofMinutes(3), ((RateLimitExceededException) exception.getCause()).getRetryDuration());
  }

  @Test
  void testHasAvailablePermits() {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(userLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    when(ipLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    assertTrue(hierarchicalRateLimiter.hasAvailablePermits("user123::192.168.1.1", 3));

    verify(userLimiter).hasAvailablePermits("user123", 3);
    verify(ipLimiter).hasAvailablePermits("192.168.1.1", 3);
  }

  @Test
  void testHasAvailablePermits_OneLevelFails() {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    when(userLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    when(ipLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(false);

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    assertFalse(hierarchicalRateLimiter.hasAvailablePermits("user123::192.168.1.1", 3));

    verify(userLimiter).hasAvailablePermits("user123", 3);
    verify(ipLimiter).hasAvailablePermits("192.168.1.1", 3);
  }

  @Test
  void testClear() {
    final RateLimiter userLimiter = mock(RateLimiter.class);
    final RateLimiter ipLimiter = mock(RateLimiter.class);

    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
            new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress())
        ),
        rateLimitingMetrics);

    hierarchicalRateLimiter.clear("user123::192.168.1.1");

    verify(userLimiter).clear("user123");
    verify(ipLimiter).clear("192.168.1.1");
  }

  @Test
  void testKeyExtractors() {
    assertEquals("user123", KeyExtractors.userId().apply("user123::192.168.1.1"));
    assertEquals("192.168.1.1", KeyExtractors.ipAddress().apply("user123::192.168.1.1"));
    assertEquals("test", KeyExtractors.identity().apply("test"));
    assertEquals("global", KeyExtractors.constant("global").apply("anything"));
    assertEquals("abc", KeyExtractors.prefix(3).apply("abcdef"));
    assertEquals("short", KeyExtractors.prefix(10).apply("short"));
  }

  @Test
  void testGetLevelCount() {
    final RateLimiter mockLimiter = mock(RateLimiter.class);
    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(
            new RateLimiterLevel("level1", mockLimiter, KeyExtractors.identity()),
            new RateLimiterLevel("level2", mockLimiter, KeyExtractors.identity())
        ),
        rateLimitingMetrics);

    assertEquals(2, hierarchicalRateLimiter.getLevelCount());
  }

  @Test
  void testGetLevel() {
    final RateLimiter mockLimiter = mock(RateLimiter.class);
    final RateLimiterLevel level1 = new RateLimiterLevel("level1", mockLimiter, KeyExtractors.identity());
    final RateLimiterLevel level2 = new RateLimiterLevel("level2", mockLimiter, KeyExtractors.identity());
    
    final HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        List.of(level1, level2),
        rateLimitingMetrics);

    assertEquals(level1, hierarchicalRateLimiter.getLevel(0));
    assertEquals(level2, hierarchicalRateLimiter.getLevel(1));
  }

  @Test
  void testEmptyLevelsThrowsException() {
    assertThrows(IllegalArgumentException.class,
        () -> new HierarchicalRateLimiter(List.of(), rateLimitingMetrics));
  }
}