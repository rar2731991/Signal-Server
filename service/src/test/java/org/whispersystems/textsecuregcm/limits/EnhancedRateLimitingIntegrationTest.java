/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MockUtils;
import org.whispersystems.textsecuregcm.util.MutableClock;

/**
 * Integration test demonstrating how the enhanced rate limiting components work together.
 */
public class EnhancedRateLimitingIntegrationTest {

  private MutableClock clock;
  private ClusterLuaScript validateScript;
  private FaultTolerantRedisClusterClient cluster;
  private ScheduledExecutorService retryExecutor;
  private ScheduledExecutorService metricsExecutor;
  private RateLimitMetricsCollector metricsCollector;
  private BurstCapacityManager burstCapacityManager;

  @BeforeEach
  void setUp() {
    clock = MockUtils.mutableClock(0);
    validateScript = mock(ClusterLuaScript.class);
    cluster = mock(FaultTolerantRedisClusterClient.class);
    retryExecutor = mock(ScheduledExecutorService.class);
    metricsExecutor = mock(ScheduledExecutorService.class);

    // Mock successful validation by default
    when(validateScript.execute(any(), any())).thenReturn(0L);

    metricsCollector = new RateLimitMetricsCollector(clock, metricsExecutor);
    burstCapacityManager = new BurstCapacityManager(
        50, // maxBurstSize
        Duration.ofSeconds(10), // burstRefillDuration
        Duration.ofMinutes(5), // bucketExpirationTime
        clock,
        retryExecutor
    );
  }

  @Test
  void testAdaptiveRateLimiterWithMetrics() throws RateLimitExceededException {
    TestSystemLoadMonitor systemLoadMonitor = new TestSystemLoadMonitor();
    
    // Create adaptive rate limiter
    AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "adaptive-test",
        () -> new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock,
        systemLoadMonitor
    );

    // Wrap with instrumentation
    InstrumentedRateLimiter instrumentedRateLimiter = new InstrumentedRateLimiter(
        "adaptive-test",
        adaptiveRateLimiter,
        metricsCollector,
        clock
    );

    // Test under low load
    systemLoadMonitor.setLoad(0.2);
    instrumentedRateLimiter.validate("test-key", 1);
    
    // Multiplier should increase
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() > 1.0);

    // Test under high load
    systemLoadMonitor.setLoad(0.9);
    instrumentedRateLimiter.validate("test-key", 1);
    
    // Multiplier should decrease
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() < 1.0);
  }

  @Test
  void testHierarchicalRateLimiterWithBurstCapacity() throws RateLimitExceededException {
    // Create user tier resolver
    Function<String, UserTier> userTierResolver = key -> {
      if (key.contains("premium")) return UserTier.PREMIUM;
      return UserTier.FREE;
    };

    // Create hierarchical rate limiter
    HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        "hierarchical-test",
        userTierResolver,
        () -> new RateLimiterConfig(10, Duration.ofSeconds(1), false), // Small bucket for testing
        validateScript,
        cluster,
        retryExecutor,
        clock
    );

    // Wrap with burst capacity
    BurstCapableRateLimiter burstCapableRateLimiter = new BurstCapableRateLimiter(
        "hierarchical-test",
        hierarchicalRateLimiter,
        burstCapacityManager
    );

    // Test free user gets base configuration
    assertEquals(10, hierarchicalRateLimiter.getConfigForTier(UserTier.FREE).bucketSize());
    
    // Test premium user gets enhanced configuration
    assertEquals(20, hierarchicalRateLimiter.getConfigForTier(UserTier.PREMIUM).bucketSize());

    // Test burst capacity works
    assertTrue(burstCapableRateLimiter.hasAvailableBurstTokens("free-user", 25));
    assertTrue(burstCapableRateLimiter.hasBurstTokensAvailable("free-user", 25));
  }

  @Test
  void testCircuitBreakerWithAdaptiveRateLimiter() throws RateLimitExceededException {
    TestSystemLoadMonitor systemLoadMonitor = new TestSystemLoadMonitor();
    
    // Create adaptive rate limiter
    AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "circuit-adaptive-test",
        () -> new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock,
        systemLoadMonitor
    );

    // Wrap with circuit breaker
    CircuitBreakerConfig circuitBreakerConfig = CircuitBreakerConfig.custom()
        .failureRateThreshold(50)
        .waitDurationInOpenState(Duration.ofSeconds(5))
        .slidingWindowSize(4)
        .minimumNumberOfCalls(2)
        .build();

    CircuitBreakerRateLimiter circuitBreakerRateLimiter = new CircuitBreakerRateLimiter(
        "circuit-adaptive-test",
        adaptiveRateLimiter,
        circuitBreakerConfig,
        true, // fail open
        clock
    );

    // Normal operation should work
    circuitBreakerRateLimiter.validate("test-key", 1);
    
    // Adaptive behavior should still work
    systemLoadMonitor.setLoad(0.1);
    circuitBreakerRateLimiter.validate("test-key", 1);
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() > 1.0);
  }

  @Test
  void testFullStackIntegration() throws RateLimitExceededException {
    // Create a complete rate limiting stack
    TestSystemLoadMonitor systemLoadMonitor = new TestSystemLoadMonitor();
    
    // 1. Base adaptive rate limiter
    AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "full-stack-test",
        () -> new RateLimiterConfig(50, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock,
        systemLoadMonitor
    );

    // 2. Add hierarchical capabilities
    Function<String, UserTier> userTierResolver = key -> {
      if (key.contains("premium")) return UserTier.PREMIUM;
      return UserTier.FREE;
    };

    HierarchicalRateLimiter hierarchicalRateLimiter = new HierarchicalRateLimiter(
        "full-stack-test",
        userTierResolver,
        adaptiveRateLimiter::config,
        validateScript,
        cluster,
        retryExecutor,
        clock
    );

    // 3. Add burst capacity
    BurstCapableRateLimiter burstCapableRateLimiter = new BurstCapableRateLimiter(
        "full-stack-test",
        hierarchicalRateLimiter,
        burstCapacityManager
    );

    // 4. Add circuit breaker
    CircuitBreakerConfig circuitBreakerConfig = CircuitBreakerConfig.custom()
        .failureRateThreshold(50)
        .waitDurationInOpenState(Duration.ofSeconds(5))
        .slidingWindowSize(4)
        .minimumNumberOfCalls(2)
        .build();

    CircuitBreakerRateLimiter circuitBreakerRateLimiter = new CircuitBreakerRateLimiter(
        "full-stack-test",
        burstCapableRateLimiter,
        circuitBreakerConfig,
        false, // fail closed
        clock
    );

    // 5. Add instrumentation
    InstrumentedRateLimiter instrumentedRateLimiter = new InstrumentedRateLimiter(
        "full-stack-test",
        circuitBreakerRateLimiter,
        metricsCollector,
        clock
    );

    // Test the complete stack
    instrumentedRateLimiter.validate("free-user", 1);
    instrumentedRateLimiter.validate("premium-user", 1);
    
    // Test adaptive behavior
    systemLoadMonitor.setLoad(0.1);
    instrumentedRateLimiter.validate("free-user", 1);
    assertTrue(adaptiveRateLimiter.getCurrentMultiplier() > 1.0);

    // Test burst capacity
    assertTrue(instrumentedRateLimiter.hasAvailablePermits("free-user", 100)); // Should use burst
  }

  @Test
  void testRateLimitExceptionHandling() {
    // Mock rate limit exceeded
    when(validateScript.execute(any(), any())).thenReturn(25L); // Deficit of 25 permits

    TestSystemLoadMonitor systemLoadMonitor = new TestSystemLoadMonitor();
    
    AdaptiveRateLimiter adaptiveRateLimiter = new AdaptiveRateLimiter(
        "exception-test",
        () -> new RateLimiterConfig(50, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock,
        systemLoadMonitor
    );

    BurstCapableRateLimiter burstCapableRateLimiter = new BurstCapableRateLimiter(
        "exception-test",
        adaptiveRateLimiter,
        burstCapacityManager
    );

    // First request should use burst tokens
    try {
      burstCapableRateLimiter.validate("test-key", 50);
      // Should succeed using burst tokens
    } catch (RateLimitExceededException e) {
      // Should not happen on first request
      throw new AssertionError("First request should succeed using burst tokens");
    }

    // Second request should fail (no more burst tokens)
    assertThrows(RateLimitExceededException.class, () -> {
      burstCapableRateLimiter.validate("test-key", 50);
    });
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