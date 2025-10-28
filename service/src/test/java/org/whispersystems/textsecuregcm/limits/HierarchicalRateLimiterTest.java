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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;

class HierarchicalRateLimiterTest {

  private RateLimiter mockAccountLimiter;
  private RateLimiter mockIpLimiter;
  private RateLimiter mockGlobalLimiter;
  private HierarchicalRateLimiter hierarchicalLimiter;

  @BeforeEach
  void setUp() {
    mockAccountLimiter = mock(RateLimiter.class);
    mockIpLimiter = mock(RateLimiter.class);
    mockGlobalLimiter = mock(RateLimiter.class);

    hierarchicalLimiter = new HierarchicalRateLimiter.Builder("test")
        .addAccountLevel(mockAccountLimiter)
        .addIpLevel(mockIpLimiter, key -> key.split(":")[1]) // Extract IP from "account:ip" format
        .addGlobalLevel(mockGlobalLimiter)
        .build();
  }

  @Test
  void testAllLevelsPass() throws RateLimitExceededException {
    // All levels allow the request
    // No exceptions should be thrown
    
    assertDoesNotThrow(() -> hierarchicalLimiter.validate("user123:192.168.1.1", 1));
    
    verify(mockAccountLimiter).validate("account:user123:192.168.1.1", 1);
    verify(mockIpLimiter).validate("ip:192.168.1.1", 1);
    verify(mockGlobalLimiter).validate("global", 1);
  }

  @Test
  void testAccountLevelFails() throws RateLimitExceededException {
    // Account level fails
    doThrow(new RateLimitExceededException(Duration.ofMinutes(1)))
        .when(mockAccountLimiter).validate(anyString(), anyInt());
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> hierarchicalLimiter.validate("user123:192.168.1.1", 1)
    );
    
    assertEquals(Duration.ofMinutes(1), exception.getRetryDuration().orElse(null));
    
    // All levels should still be checked
    verify(mockAccountLimiter).validate("account:user123:192.168.1.1", 1);
    verify(mockIpLimiter).validate("ip:192.168.1.1", 1);
    verify(mockGlobalLimiter).validate("global", 1);
  }

  @Test
  void testMultipleLevelsFail() throws RateLimitExceededException {
    // Multiple levels fail with different retry times
    doThrow(new RateLimitExceededException(Duration.ofMinutes(5)))
        .when(mockAccountLimiter).validate(anyString(), anyInt());
    doThrow(new RateLimitExceededException(Duration.ofMinutes(2)))
        .when(mockIpLimiter).validate(anyString(), anyInt());
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> hierarchicalLimiter.validate("user123:192.168.1.1", 1)
    );
    
    // Should return the most restrictive (shortest) retry time
    assertEquals(Duration.ofMinutes(2), exception.getRetryDuration().orElse(null));
  }

  @Test
  void testAsyncAllLevelsPass() {
    // All levels allow the request asynchronously
    when(mockAccountLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockIpLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockGlobalLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    
    final CompletableFuture<Void> result = hierarchicalLimiter.validateAsync("user123:192.168.1.1", 1)
        .toCompletableFuture();
    
    assertDoesNotThrow(() -> result.join());
  }

  @Test
  void testAsyncAccountLevelFails() {
    // Account level fails asynchronously
    when(mockAccountLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.failedFuture(new RateLimitExceededException(Duration.ofMinutes(3))));
    when(mockIpLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockGlobalLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(null));
    
    final CompletableFuture<Void> result = hierarchicalLimiter.validateAsync("user123:192.168.1.1", 1)
        .toCompletableFuture();
    
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> result.join()
    );
    
    assertEquals(Duration.ofMinutes(3), exception.getRetryDuration().orElse(null));
  }

  @Test
  void testHasAvailablePermitsAllTrue() {
    // All levels have available permits
    when(mockAccountLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    when(mockIpLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    when(mockGlobalLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    
    assertTrue(hierarchicalLimiter.hasAvailablePermits("user123:192.168.1.1", 1));
  }

  @Test
  void testHasAvailablePermitsOneFalse() {
    // One level doesn't have available permits
    when(mockAccountLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    when(mockIpLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(false);
    when(mockGlobalLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    
    assertFalse(hierarchicalLimiter.hasAvailablePermits("user123:192.168.1.1", 1));
  }

  @Test
  void testHasAvailablePermitsAsyncAllTrue() {
    // All levels have available permits asynchronously
    when(mockAccountLimiter.hasAvailablePermitsAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(true));
    when(mockIpLimiter.hasAvailablePermitsAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(true));
    when(mockGlobalLimiter.hasAvailablePermitsAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(true));
    
    final CompletableFuture<Boolean> result = hierarchicalLimiter.hasAvailablePermitsAsync("user123:192.168.1.1", 1)
        .toCompletableFuture();
    
    assertTrue(result.join());
  }

  @Test
  void testHasAvailablePermitsAsyncOneFalse() {
    // One level doesn't have available permits asynchronously
    when(mockAccountLimiter.hasAvailablePermitsAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(true));
    when(mockIpLimiter.hasAvailablePermitsAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(false));
    when(mockGlobalLimiter.hasAvailablePermitsAsync(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(true));
    
    final CompletableFuture<Boolean> result = hierarchicalLimiter.hasAvailablePermitsAsync("user123:192.168.1.1", 1)
        .toCompletableFuture();
    
    assertFalse(result.join());
  }

  @Test
  void testClearAllLevels() {
    hierarchicalLimiter.clear("user123:192.168.1.1");
    
    verify(mockAccountLimiter).clear("account:user123:192.168.1.1");
    verify(mockIpLimiter).clear("ip:192.168.1.1");
    verify(mockGlobalLimiter).clear("global");
  }

  @Test
  void testClearAsyncAllLevels() {
    when(mockAccountLimiter.clearAsync(anyString()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockIpLimiter.clearAsync(anyString()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(mockGlobalLimiter.clearAsync(anyString()))
        .thenReturn(CompletableFuture.completedFuture(null));
    
    final CompletableFuture<Void> result = hierarchicalLimiter.clearAsync("user123:192.168.1.1")
        .toCompletableFuture();
    
    assertDoesNotThrow(() -> result.join());
    
    verify(mockAccountLimiter).clearAsync("account:user123:192.168.1.1");
    verify(mockIpLimiter).clearAsync("ip:192.168.1.1");
    verify(mockGlobalLimiter).clearAsync("global");
  }

  @Test
  void testConfigurationAccess() {
    final RateLimiterConfig mockConfig = new RateLimiterConfig(10, Duration.ofMinutes(1), false);
    when(mockAccountLimiter.config()).thenReturn(mockConfig);
    
    final RateLimiterConfig config = hierarchicalLimiter.config();
    assertEquals(mockConfig, config);
  }

  @Test
  void testGetLevels() {
    final var levels = hierarchicalLimiter.getLevels();
    assertEquals(3, levels.size());
    
    // Verify levels are sorted by priority
    assertEquals("account", levels.get(0).name());
    assertEquals(1, levels.get(0).priority());
    assertEquals("ip", levels.get(1).name());
    assertEquals(2, levels.get(1).priority());
    assertEquals("global", levels.get(2).name());
    assertEquals(3, levels.get(2).priority());
  }

  @Test
  void testGetConfigForLevel() {
    final RateLimiterConfig mockAccountConfig = new RateLimiterConfig(5, Duration.ofMinutes(1), false);
    final RateLimiterConfig mockIpConfig = new RateLimiterConfig(100, Duration.ofMinutes(5), true);
    
    when(mockAccountLimiter.config()).thenReturn(mockAccountConfig);
    when(mockIpLimiter.config()).thenReturn(mockIpConfig);
    
    assertEquals(mockAccountConfig, hierarchicalLimiter.getConfigForLevel("account"));
    assertEquals(mockIpConfig, hierarchicalLimiter.getConfigForLevel("ip"));
    
    assertThrows(IllegalArgumentException.class, 
        () -> hierarchicalLimiter.getConfigForLevel("nonexistent"));
  }

  @Test
  void testBuilderValidation() {
    // Test that builder requires at least one level
    assertThrows(IllegalArgumentException.class, 
        () -> new HierarchicalRateLimiter.Builder("test").build());
  }

  @Test
  void testCustomKeyExtractor() throws RateLimitExceededException {
    final Function<String, String> customExtractor = key -> "custom:" + key.toUpperCase();
    
    final HierarchicalRateLimiter customLimiter = new HierarchicalRateLimiter.Builder("custom")
        .addLevel("custom", 1, mockAccountLimiter, customExtractor)
        .build();
    
    customLimiter.validate("testkey", 1);
    
    verify(mockAccountLimiter).validate("custom:TESTKEY", 1);
  }
}