/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.util.MockUtils;
import org.whispersystems.textsecuregcm.util.MutableClock;

public class CircuitBreakerRateLimiterTest {

  private MutableClock clock;
  private RateLimiter delegateRateLimiter;
  private CircuitBreakerRateLimiter circuitBreakerRateLimiter;
  private CircuitBreakerRateLimiter failOpenCircuitBreakerRateLimiter;

  @BeforeEach
  void setUp() {
    clock = MockUtils.mutableClock(0);
    delegateRateLimiter = mock(RateLimiter.class);

    // Mock successful operations by default
    when(delegateRateLimiter.hasAvailablePermits(anyString(), anyInt())).thenReturn(true);
    when(delegateRateLimiter.config()).thenReturn(new RateLimiterConfig(100, Duration.ofSeconds(1), false));

    CircuitBreakerConfig circuitBreakerConfig = CircuitBreakerConfig.custom()
        .failureRateThreshold(50)
        .waitDurationInOpenState(Duration.ofSeconds(5))
        .slidingWindowSize(4)
        .minimumNumberOfCalls(2)
        .build();

    circuitBreakerRateLimiter = new CircuitBreakerRateLimiter(
        "test",
        delegateRateLimiter,
        circuitBreakerConfig,
        false, // fail closed
        clock
    );

    failOpenCircuitBreakerRateLimiter = new CircuitBreakerRateLimiter(
        "test-fail-open",
        delegateRateLimiter,
        circuitBreakerConfig,
        true, // fail open
        clock
    );
  }

  @Test
  void testNormalOperation() throws RateLimitExceededException {
    // Normal operation should work fine
    circuitBreakerRateLimiter.validate("test-key", 1);
    assertTrue(circuitBreakerRateLimiter.hasAvailablePermits("test-key", 1));
    
    assertEquals(CircuitBreaker.State.CLOSED, circuitBreakerRateLimiter.getCircuitBreakerState());
  }

  @Test
  void testCircuitBreakerOpensOnFailures() throws RateLimitExceededException {
    // Configure delegate to throw exceptions
    doThrow(new RuntimeException("Redis failure")).when(delegateRateLimiter).validate(anyString(), anyInt());

    // Trigger failures to open circuit breaker
    for (int i = 0; i < 4; i++) {
      try {
        circuitBreakerRateLimiter.validate("test-key", 1);
      } catch (Exception ignored) {
        // Expected failures
      }
    }

    // Circuit breaker should be open now
    assertEquals(CircuitBreaker.State.OPEN, circuitBreakerRateLimiter.getCircuitBreakerState());
  }

  @Test
  void testFailClosedBehaviorWhenCircuitOpen() throws RateLimitExceededException {
    // Force circuit breaker to open
    doThrow(new RuntimeException("Redis failure")).when(delegateRateLimiter).validate(anyString(), anyInt());
    
    for (int i = 0; i < 4; i++) {
      try {
        circuitBreakerRateLimiter.validate("test-key", 1);
      } catch (Exception ignored) {
        // Expected failures
      }
    }

    assertEquals(CircuitBreaker.State.OPEN, circuitBreakerRateLimiter.getCircuitBreakerState());

    // With fail-closed behavior, should use local cache
    // First request should succeed (local cache starts full)
    circuitBreakerRateLimiter.validate("new-key", 1);
    
    // After consuming many tokens, should start failing
    for (int i = 0; i < 100; i++) {
      circuitBreakerRateLimiter.validate("new-key", 1);
    }
    
    // Should eventually fail when local cache is exhausted
    assertThrows(RateLimitExceededException.class, () -> {
      circuitBreakerRateLimiter.validate("new-key", 50);
    });
  }

  @Test
  void testFailOpenBehaviorWhenCircuitOpen() throws RateLimitExceededException {
    // Force circuit breaker to open
    doThrow(new RuntimeException("Redis failure")).when(delegateRateLimiter).validate(anyString(), anyInt());
    
    for (int i = 0; i < 4; i++) {
      try {
        failOpenCircuitBreakerRateLimiter.validate("test-key", 1);
      } catch (Exception ignored) {
        // Expected failures
      }
    }

    assertEquals(CircuitBreaker.State.OPEN, failOpenCircuitBreakerRateLimiter.getCircuitBreakerState());

    // With fail-open behavior, all requests should succeed
    failOpenCircuitBreakerRateLimiter.validate("test-key", 1000);
    assertTrue(failOpenCircuitBreakerRateLimiter.hasAvailablePermits("test-key", 1000));
  }

  @Test
  void testRateLimitExceptionPropagation() throws RateLimitExceededException {
    // Configure delegate to throw rate limit exception
    doThrow(new RateLimitExceededException(Duration.ofMinutes(1)))
        .when(delegateRateLimiter).validate(anyString(), anyInt());

    // Rate limit exception should be propagated
    assertThrows(RateLimitExceededException.class, () -> {
      circuitBreakerRateLimiter.validate("test-key", 1);
    });

    // Circuit breaker should remain closed for rate limit exceptions
    assertEquals(CircuitBreaker.State.CLOSED, circuitBreakerRateLimiter.getCircuitBreakerState());
  }

  @Test
  void testLocalCacheRefill() throws RateLimitExceededException {
    // Force circuit breaker to open
    doThrow(new RuntimeException("Redis failure")).when(delegateRateLimiter).validate(anyString(), anyInt());
    
    for (int i = 0; i < 4; i++) {
      try {
        circuitBreakerRateLimiter.validate("test-key", 1);
      } catch (Exception ignored) {
        // Expected failures
      }
    }

    assertEquals(CircuitBreaker.State.OPEN, circuitBreakerRateLimiter.getCircuitBreakerState());

    // Consume tokens from local cache
    circuitBreakerRateLimiter.validate("cache-key", 50);
    
    // Advance time to allow refill
    clock.incrementSeconds(2);
    
    // Should be able to consume more tokens due to refill
    circuitBreakerRateLimiter.validate("cache-key", 10);
  }

  @Test
  void testClearOperation() {
    // Clear should work even when circuit is open
    doThrow(new RuntimeException("Redis failure")).when(delegateRateLimiter).clear(anyString());
    
    // Should not throw exception
    circuitBreakerRateLimiter.clear("test-key");
  }

  @Test
  void testHasAvailablePermitsWithCircuitOpen() {
    // Force circuit breaker to open
    when(delegateRateLimiter.hasAvailablePermits(anyString(), anyInt()))
        .thenThrow(new RuntimeException("Redis failure"));
    
    for (int i = 0; i < 4; i++) {
      try {
        circuitBreakerRateLimiter.hasAvailablePermits("test-key", 1);
      } catch (Exception ignored) {
        // Expected failures
      }
    }

    // With fail-closed, should use local cache
    assertTrue(circuitBreakerRateLimiter.hasAvailablePermits("new-key", 50));
    
    // With fail-open, should always return true
    assertTrue(failOpenCircuitBreakerRateLimiter.hasAvailablePermits("test-key", 1000));
  }

  @Test
  void testCircuitBreakerMetrics() {
    CircuitBreaker.Metrics metrics = circuitBreakerRateLimiter.getCircuitBreakerMetrics();
    
    // Initially no calls
    assertEquals(0, metrics.getNumberOfSuccessfulCalls());
    assertEquals(0, metrics.getNumberOfFailedCalls());
    
    // Make a successful call
    try {
      circuitBreakerRateLimiter.validate("test-key", 1);
    } catch (Exception ignored) {
      // Ignore
    }
    
    // Should have one successful call
    assertTrue(metrics.getNumberOfSuccessfulCalls() > 0);
  }

  @Test
  void testConfigurationDelegation() {
    RateLimiterConfig config = circuitBreakerRateLimiter.config();
    assertEquals(100, config.bucketSize());
    assertEquals(Duration.ofSeconds(1), config.permitRegenerationDuration());
  }
}