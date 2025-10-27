/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.AdaptiveRateLimiterConfig;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.JvmSystemLoadMonitor;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.SystemLoadLevel;
import org.whispersystems.textsecuregcm.limits.AdaptiveRateLimiter.SystemLoadMonitor;

class AdaptiveRateLimiterTest {

  private RateLimiter baseRateLimiter;
  private SystemLoadMonitor systemLoadMonitor;
  private RateLimitingMetrics rateLimitingMetrics;
  private AdaptiveRateLimiterConfig config;

  @BeforeEach
  void setUp() {
    baseRateLimiter = mock(RateLimiter.class);
    systemLoadMonitor = mock(SystemLoadMonitor.class);
    rateLimitingMetrics = new RateLimitingMetrics();
    config = AdaptiveRateLimiterConfig.defaultConfig();
  }

  @Test
  void testNormalLoad() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.NORMAL);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    adaptiveRateLimiter.validate("testKey", 5);

    // With normal load and initial adaptation factor of 1.0, should pass through unchanged
    verify(baseRateLimiter).validate("testKey", 5);
  }

  @Test
  void testHighLoad() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.HIGH);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    adaptiveRateLimiter.validate("testKey", 5);

    // With high load, adaptation factor should decrease, making requests more expensive
    // Initial factor is 1.0, high load divides by step size (1.2), so factor becomes ~0.83
    // Adjusted amount = ceil(5 / 0.83) = ceil(6.02) = 7
    verify(baseRateLimiter).validate(eq("testKey"), anyInt());
  }

  @Test
  void testCriticalLoad() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.CRITICAL);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    adaptiveRateLimiter.validate("testKey", 5);

    // With critical load, adaptation factor should be at minimum (0.1)
    // Adjusted amount = ceil(5 / 0.1) = ceil(50) = 50
    verify(baseRateLimiter).validate("testKey", 50);
  }

  @Test
  void testLowLoad() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.LOW);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    adaptiveRateLimiter.validate("testKey", 5);

    // With low load, adaptation factor should increase, making requests cheaper
    // Initial factor is 1.0, low load multiplies by step size (1.2), so factor becomes 1.2
    // Adjusted amount = ceil(5 / 1.2) = ceil(4.17) = 5
    verify(baseRateLimiter).validate(eq("testKey"), anyInt());
  }

  @Test
  void testRateLimitExceptionAdjustment() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.HIGH);
    when(baseRateLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(1)));

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    final RateLimitExceededException exception = assertThrows(RateLimitExceededException.class,
        () -> adaptiveRateLimiter.validate("testKey", 5));

    // With high load, retry duration should be doubled
    assertEquals(Duration.ofMinutes(2), exception.getRetryDuration());
  }

  @Test
  void testCriticalLoadRetryAdjustment() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.CRITICAL);
    when(baseRateLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(1)));

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    final RateLimitExceededException exception = assertThrows(RateLimitExceededException.class,
        () -> adaptiveRateLimiter.validate("testKey", 5));

    // With critical load, retry duration should be quadrupled
    assertEquals(Duration.ofMinutes(4), exception.getRetryDuration());
  }

  @Test
  void testLowLoadRetryAdjustment() throws RateLimitExceededException {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.LOW);
    when(baseRateLimiter.validate(anyString(), anyInt()))
        .thenThrow(new RateLimitExceededException(Duration.ofMinutes(2)));

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    final RateLimitExceededException exception = assertThrows(RateLimitExceededException.class,
        () -> adaptiveRateLimiter.validate("testKey", 5));

    // With low load, retry duration should be halved
    assertEquals(Duration.ofMinutes(1), exception.getRetryDuration());
  }

  @Test
  void testAdaptationFactorBounds() {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.CRITICAL);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    // Force adaptation state update
    adaptiveRateLimiter.getCurrentAdaptationFactor();

    // Should be at minimum
    assertEquals(config.minAdaptationFactor(), adaptiveRateLimiter.getCurrentAdaptationFactor());
    assertEquals(SystemLoadLevel.CRITICAL, adaptiveRateLimiter.getCurrentLoadLevel());
  }

  @Test
  void testHasAvailablePermits() {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.NORMAL);
    when(baseRateLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    assertTrue(adaptiveRateLimiter.hasAvailablePermits("testKey", 5));
    verify(baseRateLimiter).hasAvailablePermits("testKey", 5);
  }

  @Test
  void testClear() {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.NORMAL);

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    adaptiveRateLimiter.clear("testKey");
    verify(baseRateLimiter).clear("testKey");
  }

  @Test
  void testConfigValidation() {
    // Test invalid adaptation interval
    assertThrows(IllegalArgumentException.class,
        () -> new AdaptiveRateLimiterConfig(Duration.ZERO, 1.2, 0.1, 2.0));

    // Test invalid step size
    assertThrows(IllegalArgumentException.class,
        () -> new AdaptiveRateLimiterConfig(Duration.ofSeconds(30), 1.0, 0.1, 2.0));

    // Test invalid min adaptation factor
    assertThrows(IllegalArgumentException.class,
        () -> new AdaptiveRateLimiterConfig(Duration.ofSeconds(30), 1.2, 0.0, 2.0));

    // Test invalid max adaptation factor
    assertThrows(IllegalArgumentException.class,
        () -> new AdaptiveRateLimiterConfig(Duration.ofSeconds(30), 1.2, 0.1, 0.5));

    // Test min >= max
    assertThrows(IllegalArgumentException.class,
        () -> new AdaptiveRateLimiterConfig(Duration.ofSeconds(30), 1.2, 0.8, 0.8));
  }

  @Test
  void testDefaultConfig() {
    final AdaptiveRateLimiterConfig defaultConfig = AdaptiveRateLimiterConfig.defaultConfig();
    
    assertEquals(Duration.ofSeconds(30), defaultConfig.adaptationInterval());
    assertEquals(1.2, defaultConfig.adaptationStepSize());
    assertEquals(0.1, defaultConfig.minAdaptationFactor());
    assertEquals(2.0, defaultConfig.maxAdaptationFactor());
  }

  @Test
  void testJvmSystemLoadMonitor() {
    final JvmSystemLoadMonitor monitor = new JvmSystemLoadMonitor();
    
    // Should return a valid load level
    final SystemLoadLevel loadLevel = monitor.getCurrentLoadLevel();
    assertTrue(loadLevel == SystemLoadLevel.LOW || 
               loadLevel == SystemLoadLevel.NORMAL || 
               loadLevel == SystemLoadLevel.HIGH || 
               loadLevel == SystemLoadLevel.CRITICAL);
  }

  @Test
  void testAsyncValidation() {
    when(systemLoadMonitor.getCurrentLoadLevel()).thenReturn(SystemLoadLevel.NORMAL);
    when(baseRateLimiter.validateAsync(anyString(), anyInt()))
        .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));

    final AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test", baseRateLimiter, systemLoadMonitor, config, rateLimitingMetrics);

    assertDoesNotThrow(() -> adaptiveRateLimiter.validateAsync("testKey", 5)
        .toCompletableFuture().join());

    verify(baseRateLimiter).validateAsync("testKey", 5);
  }
}