/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MockUtils;
import org.whispersystems.textsecuregcm.util.MutableClock;

public class AdaptiveRateLimiterTest {

  private MutableClock clock;
  private TestSystemLoadMonitor systemLoadMonitor;
  private ClusterLuaScript validateScript;
  private FaultTolerantRedisClusterClient cluster;
  private ScheduledExecutorService retryExecutor;
  private AdaptiveRateLimiter adaptiveRateLimiter;

  @BeforeEach
  void setUp() {
    clock = MockUtils.mutableClock(0);
    systemLoadMonitor = new TestSystemLoadMonitor();
    validateScript = mock(ClusterLuaScript.class);
    cluster = mock(FaultTolerantRedisClusterClient.class);
    retryExecutor = mock(ScheduledExecutorService.class);

    // Mock successful validation by default
    when(validateScript.execute(any(), any())).thenReturn(0L);

    adaptiveRateLimiter = new AdaptiveRateLimiter(
        "test",
        () -> new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock,
        systemLoadMonitor
    );
  }

  @Test
  void testLowLoadIncreasesMultiplier() throws RateLimitExceededException {
    // Set low system load
    systemLoadMonitor.setLoad(0.2);

    // Initial multiplier should be 1.0
    assertEquals(1.0, adaptiveRateLimiter.getCurrentMultiplier(), 0.001);

    // Trigger validation to update multiplier
    adaptiveRateLimiter.validate("test-key", 1);

    // Multiplier should increase due to low load
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() > 1.0);
  }

  @Test
  void testHighLoadDecreasesMultiplier() throws RateLimitExceededException {
    // Set high system load
    systemLoadMonitor.setLoad(0.9);

    // Initial multiplier should be 1.0
    assertEquals(1.0, adaptiveRateLimiter.getCurrentMultiplier(), 0.001);

    // Trigger validation to update multiplier
    adaptiveRateLimiter.validate("test-key", 1);

    // Multiplier should decrease due to high load
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() < 1.0);
  }

  @Test
  void testMediumLoadMaintainsMultiplier() throws RateLimitExceededException {
    // Set medium system load
    systemLoadMonitor.setLoad(0.5);

    // Initial multiplier should be 1.0
    assertEquals(1.0, adaptiveRateLimiter.getCurrentMultiplier(), 0.001);

    // Trigger validation to update multiplier
    adaptiveRateLimiter.validate("test-key", 1);

    // Multiplier should remain close to 1.0 for medium load
    assertEquals(1.0, adaptiveRateLimiter.getCurrentMultiplier(), 0.001);
  }

  @Test
  void testMultiplierBounds() throws RateLimitExceededException {
    // Test minimum bound
    systemLoadMonitor.setLoad(1.0); // Maximum load
    
    // Trigger multiple validations to drive multiplier down
    for (int i = 0; i < 20; i++) {
      adaptiveRateLimiter.validate("test-key", 1);
    }
    
    // Multiplier should not go below minimum
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() >= 0.1);

    // Test maximum bound
    systemLoadMonitor.setLoad(0.0); // Minimum load
    
    // Trigger multiple validations to drive multiplier up
    for (int i = 0; i < 20; i++) {
      adaptiveRateLimiter.validate("test-key", 1);
    }
    
    // Multiplier should not go above maximum
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() <= 2.0);
  }

  @Test
  void testSystemLoadMonitorException() throws RateLimitExceededException {
    // Create a monitor that throws exceptions
    AdaptiveRateLimiter.SystemLoadMonitor faultyMonitor = () -> {
      throw new RuntimeException("System load monitor failure");
    };

    AdaptiveRateLimiter faultyAdaptiveRateLimiter = new AdaptiveRateLimiter(
        "test-faulty",
        () -> new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock,
        faultyMonitor
    );

    // Should not throw exception and should maintain current multiplier
    double initialMultiplier = faultyAdaptiveRateLimiter.getCurrentMultiplier();
    faultyAdaptiveRateLimiter.validate("test-key", 1);
    assertEquals(initialMultiplier, faultyAdaptiveRateLimiter.getCurrentMultiplier(), 0.001);
  }

  @Test
  void testRateLimitExceptionPropagation() {
    // Mock rate limit exceeded
    when(validateScript.execute(any(), any())).thenReturn(50L); // Deficit of 50 permits

    systemLoadMonitor.setLoad(0.5);

    assertThrows(RateLimitExceededException.class, () -> {
      adaptiveRateLimiter.validate("test-key", 100);
    });
  }

  @Test
  void testConfigurationAdaptation() throws RateLimitExceededException {
    // Set low load to increase multiplier
    systemLoadMonitor.setLoad(0.1);
    adaptiveRateLimiter.validate("test-key", 1);

    RateLimiterConfig config = adaptiveRateLimiter.config();
    
    // Bucket size should be larger than base (100) due to increased multiplier
    assertTrue(config.bucketSize() >= 100);
  }

  /**
   * Test implementation of SystemLoadMonitor for testing purposes.
   */
  private static class TestSystemLoadMonitor implements AdaptiveRateLimiter.SystemLoadMonitor {
    private double load = 0.5; // Default medium load

    void setLoad(double load) {
      this.load = Math.max(0.0, Math.min(1.0, load));
    }

    @Override
    public double getCurrentLoad() {
      return load;
    }
  }
}