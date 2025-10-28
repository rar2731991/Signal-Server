/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;

class HierarchicalRateLimiterTest {

  private RateLimiter mockUserLimiter;
  private RateLimiter mockIpLimiter;
  private RateLimiter mockGlobalLimiter;
  private HierarchicalRateLimiter hierarchicalLimiter;

  @BeforeEach
  void setUp() {
    mockUserLimiter = mock(RateLimiter.class);
    mockIpLimiter = mock(RateLimiter.class);
    mockGlobalLimiter = mock(RateLimiter.class);

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false
    );

    hierarchicalLimiter = new HierarchicalRateLimiter(
        "test-hierarchical",
        () -> config,
        List.of(mockUserLimiter, mockIpLimiter, mockGlobalLimiter),
        List.of("user", "ip", "global")
    );
  }

  @Test
  void testSuccessfulValidation() throws RateLimitExceededException {
    // All limiters allow the request
    // No exceptions thrown

    assertDoesNotThrow(() -> hierarchicalLimiter.validate("testkey", 5));

    // Verify all limiters were called
    verify(mockUserLimiter).validate("user::testkey", 5);
    verify(mockIpLimiter).validate("ip::testkey", 5);
    verify(mockGlobalLimiter).validate("global::testkey", 5);
  }

  @Test
  void testFirstLimiterRejects() throws RateLimitExceededException {
    // First limiter (user) rejects
    doThrow(new RateLimitExceededException(Duration.ofSeconds(30)))
        .when(mockUserLimiter).validate("user::testkey", 5);

    assertThrows(RateLimitExceededException.class,
        () -> hierarchicalLimiter.validate("testkey", 5));

    // Verify only first limiter was called
    verify(mockUserLimiter).validate("user::testkey", 5);
    verify(mockIpLimiter, never()).validate(anyString(), anyInt());
    verify(mockGlobalLimiter, never()).validate(anyString(), anyInt());
  }

  @Test
  void testSecondLimiterRejects() throws RateLimitExceededException {
    // Second limiter (IP) rejects
    doThrow(new RateLimitExceededException(Duration.ofSeconds(60)))
        .when(mockIpLimiter).validate("ip::testkey", 5);

    assertThrows(RateLimitExceededException.class,
        () -> hierarchicalLimiter.validate("testkey", 5));

    // Verify first two limiters were called
    verify(mockUserLimiter).validate("user::testkey", 5);
    verify(mockIpLimiter).validate("ip::testkey", 5);
    verify(mockGlobalLimiter, never()).validate(anyString(), anyInt());

    // Verify rollback was attempted (clear called on first limiter)
    verify(mockUserLimiter).clear("user::testkey");
  }

  @Test
  void testThirdLimiterRejects() throws RateLimitExceededException {
    // Third limiter (global) rejects
    doThrow(new RateLimitExceededException(Duration.ofSeconds(120)))
        .when(mockGlobalLimiter).validate("global::testkey", 5);

    assertThrows(RateLimitExceededException.class,
        () -> hierarchicalLimiter.validate("testkey", 5));

    // Verify all limiters were called
    verify(mockUserLimiter).validate("user::testkey", 5);
    verify(mockIpLimiter).validate("ip::testkey", 5);
    verify(mockGlobalLimiter).validate("global::testkey", 5);

    // Verify rollback was attempted (clear called on first two limiters)
    verify(mockUserLimiter).clear("user::testkey");
    verify(mockIpLimiter).clear("ip::testkey");
  }

  @Test
  void testAsyncValidation() {
    // All limiters allow the request
    when(mockUserLimiter.validateAsync("user::testkey", 5))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockIpLimiter.validateAsync("ip::testkey", 5))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockGlobalLimiter.validateAsync("global::testkey", 5))
        .thenReturn(CompletableFuture.completedFuture(null));

    final CompletableFuture<Void> result = hierarchicalLimiter.validateAsync("testkey", 5)
        .toCompletableFuture();

    assertDoesNotThrow(() -> result.get());
  }

  @Test
  void testAsyncValidationWithRejection() {
    // First limiter allows, second rejects
    when(mockUserLimiter.validateAsync("user::testkey", 5))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockIpLimiter.validateAsync("ip::testkey", 5))
        .thenReturn(CompletableFuture.failedFuture(
            new RateLimitExceededException(Duration.ofSeconds(60))));

    final CompletableFuture<Void> result = hierarchicalLimiter.validateAsync("testkey", 5)
        .toCompletableFuture();

    assertThrows(Exception.class, () -> result.get());
  }

  @Test
  void testHasAvailablePermits() {
    // All limiters have permits
    when(mockUserLimiter.hasAvailablePermits("user::testkey", 3)).thenReturn(true);
    when(mockIpLimiter.hasAvailablePermits("ip::testkey", 3)).thenReturn(true);
    when(mockGlobalLimiter.hasAvailablePermits("global::testkey", 3)).thenReturn(true);

    assertTrue(hierarchicalLimiter.hasAvailablePermits("testkey", 3));

    // One limiter doesn't have permits
    when(mockIpLimiter.hasAvailablePermits("ip::testkey", 3)).thenReturn(false);

    assertFalse(hierarchicalLimiter.hasAvailablePermits("testkey", 3));
  }

  @Test
  void testHasAvailablePermitsAsync() {
    // All limiters have permits
    when(mockUserLimiter.hasAvailablePermitsAsync("user::testkey", 3))
        .thenReturn(CompletableFuture.completedFuture(true));
    when(mockIpLimiter.hasAvailablePermitsAsync("ip::testkey", 3))
        .thenReturn(CompletableFuture.completedFuture(true));
    when(mockGlobalLimiter.hasAvailablePermitsAsync("global::testkey", 3))
        .thenReturn(CompletableFuture.completedFuture(true));

    final CompletableFuture<Boolean> result = hierarchicalLimiter.hasAvailablePermitsAsync("testkey", 3)
        .toCompletableFuture();

    assertDoesNotThrow(() -> assertTrue(result.get()));
  }

  @Test
  void testClear() {
    hierarchicalLimiter.clear("testkey");

    // Verify all limiters were cleared
    verify(mockUserLimiter).clear("user::testkey");
    verify(mockIpLimiter).clear("ip::testkey");
    verify(mockGlobalLimiter).clear("global::testkey");
  }

  @Test
  void testClearAsync() {
    when(mockUserLimiter.clearAsync("user::testkey"))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockIpLimiter.clearAsync("ip::testkey"))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockGlobalLimiter.clearAsync("global::testkey"))
        .thenReturn(CompletableFuture.completedFuture(null));

    final CompletableFuture<Void> result = hierarchicalLimiter.clearAsync("testkey")
        .toCompletableFuture();

    assertDoesNotThrow(() -> result.get());
  }

  @Test
  void testGetRateLimiters() {
    final List<RateLimiter> limiters = hierarchicalLimiter.getRateLimiters();
    assertEquals(3, limiters.size());
    assertEquals(mockUserLimiter, limiters.get(0));
    assertEquals(mockIpLimiter, limiters.get(1));
    assertEquals(mockGlobalLimiter, limiters.get(2));
  }

  @Test
  void testGetLimiterNames() {
    final List<String> names = hierarchicalLimiter.getLimiterNames();
    assertEquals(3, names.size());
    assertEquals("user", names.get(0));
    assertEquals("ip", names.get(1));
    assertEquals("global", names.get(2));
  }

  @Test
  void testInvalidConstruction() {
    final List<RateLimiter> limiters = List.of(mockUserLimiter, mockIpLimiter);
    final List<String> names = List.of("user", "ip", "global"); // Mismatched size

    assertThrows(IllegalArgumentException.class, () -> new HierarchicalRateLimiter(
        "test",
        () -> new EnhancedRateLimiterConfig(100, Duration.ofSeconds(1), false),
        limiters,
        names
    ));
  }
}