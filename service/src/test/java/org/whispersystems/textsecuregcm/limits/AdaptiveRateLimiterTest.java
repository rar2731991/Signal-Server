/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.whispersystems.textsecuregcm.util.MutableClock;

class AdaptiveRateLimiterTest {

  private RateLimiter mockDelegateRateLimiter;
  private SystemLoadMonitor mockSystemLoadMonitor;
  private ScheduledExecutorService mockScheduler;
  private MutableClock clock;
  private AdaptiveRateLimiterConfig config;
  private AdaptiveRateLimiter adaptiveRateLimiter;

  @BeforeEach
  void setUp() {
    mockDelegateRateLimiter = mock(RateLimiter.class);
    mockSystemLoadMonitor = mock(SystemLoadMonitor.class);
    mockScheduler = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);

    final RateLimiterConfig baseConfig = new RateLimiterConfig(
        100, Duration.ofSeconds(1), false);
    
    config = AdaptiveRateLimiterConfig.defaultConfig(baseConfig);

    adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test-adaptive",
        mockDelegateRateLimiter,
        mockSystemLoadMonitor,
        config,
        mockScheduler,
        clock
    );
  }

  @Test
  void testSchedulesPeriodicAdaptation() {
    verify(mockScheduler).scheduleAtFixedRate(
        any(Runnable.class),
        eq(config.adaptationInterval().toSeconds()),
        eq(config.adaptationInterval().toSeconds()),
        eq(TimeUnit.SECONDS)
    );
  }

  @Test
  void testDelegatesValidationCalls() throws Exception {
    adaptiveRateLimiter.validate("test-key", 5);
    verify(mockDelegateRateLimiter).validate("test-key", 5);

    adaptiveRateLimiter.validateAsync("test-key", 3);
    verify(mockDelegateRateLimiter).validateAsync("test-key", 3);

    adaptiveRateLimiter.hasAvailablePermits("test-key", 2);
    verify(mockDelegateRateLimiter).hasAvailablePermits("test-key", 2);

    adaptiveRateLimiter.clear("test-key");
    verify(mockDelegateRateLimiter).clear("test-key");
  }

  @Test
  void testAdaptationWithHighLoad() {
    // Setup high load conditions
    final SystemLoadMetrics highLoadMetrics = new SystemLoadMetrics(
        0.9,  // high CPU
        0.9,  // high memory
        Duration.ofSeconds(2)  // high response time
    );
    when(mockSystemLoadMonitor.getCurrentMetrics()).thenReturn(highLoadMetrics);

    // Capture the scheduled adaptation task
    final ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(mockScheduler).scheduleAtFixedRate(
        taskCaptor.capture(), anyLong(), anyLong(), any(TimeUnit.class));

    // Advance time to trigger adaptation
    clock.incrementSeconds(config.adaptationInterval().toSeconds() + 1);

    // Execute the adaptation task
    taskCaptor.getValue().run();

    // Verify multiplier is reduced for high load
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() < 1.0);
  }

  @Test
  void testAdaptationWithLowLoad() {
    // Setup low load conditions
    final SystemLoadMetrics lowLoadMetrics = new SystemLoadMetrics(
        0.1,  // low CPU
        0.2,  // low memory
        Duration.ofMillis(50)  // low response time
    );
    when(mockSystemLoadMonitor.getCurrentMetrics()).thenReturn(lowLoadMetrics);

    // Capture the scheduled adaptation task
    final ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(mockScheduler).scheduleAtFixedRate(
        taskCaptor.capture(), anyLong(), anyLong(), any(TimeUnit.class));

    // Advance time to trigger adaptation
    clock.incrementSeconds(config.adaptationInterval().toSeconds() + 1);

    // Execute the adaptation task
    taskCaptor.getValue().run();

    // Verify multiplier is increased for low load
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() > 1.0);
  }

  @Test
  void testMultiplierBounds() {
    // Test that multiplier stays within configured bounds
    final SystemLoadMetrics extremeHighLoad = new SystemLoadMetrics(
        1.0, 1.0, Duration.ofMinutes(1));
    when(mockSystemLoadMonitor.getCurrentMetrics()).thenReturn(extremeHighLoad);

    final ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(mockScheduler).scheduleAtFixedRate(
        taskCaptor.capture(), anyLong(), anyLong(), any(TimeUnit.class));

    clock.incrementSeconds(config.adaptationInterval().toSeconds() + 1);
    taskCaptor.getValue().run();

    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() >= config.minMultiplier());
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() <= config.maxMultiplier());
  }

  @Test
  void testConfigValidation() {
    final RateLimiterConfig baseConfig = new RateLimiterConfig(
        100, Duration.ofSeconds(1), false);
    
    final AdaptiveRateLimiterConfig validConfig = 
        AdaptiveRateLimiterConfig.defaultConfig(baseConfig);
    
    assertTrue(validConfig.hasValidThresholds());
    assertTrue(validConfig.hasPositiveAdaptationInterval());
  }

  @Test
  void testMinimumChangeThreshold() {
    // Setup metrics that would result in small change
    final SystemLoadMetrics slightlyHighLoad = new SystemLoadMetrics(
        0.6, 0.5, Duration.ofMillis(200));
    when(mockSystemLoadMonitor.getCurrentMetrics()).thenReturn(slightlyHighLoad);

    final ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(mockScheduler).scheduleAtFixedRate(
        taskCaptor.capture(), anyLong(), anyLong(), any(TimeUnit.class));

    final double initialMultiplier = adaptiveRateLimiter.getCurrentMultiplier();
    
    clock.incrementSeconds(config.adaptationInterval().toSeconds() + 1);
    taskCaptor.getValue().run();

    // Multiplier should not change if change is below threshold
    assertEquals(initialMultiplier, adaptiveRateLimiter.getCurrentMultiplier(), 0.001);
  }
}