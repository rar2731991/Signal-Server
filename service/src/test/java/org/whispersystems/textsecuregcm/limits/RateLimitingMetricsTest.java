/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RateLimitingMetricsTest {

  private RateLimitingMetrics rateLimitingMetrics;

  @BeforeEach
  void setUp() {
    Metrics.globalRegistry.clear();
    rateLimitingMetrics = new RateLimitingMetrics();
  }

  @AfterEach
  void tearDown() {
    Metrics.globalRegistry.clear();
  }

  @Test
  void testGlobalMetricsRegistration() {
    // Verify that global metrics are registered
    assertNotNull(Metrics.globalRegistry.find("rate.limiting.metrics.validation.requests.total").counter());
    assertNotNull(Metrics.globalRegistry.find("rate.limiting.metrics.validation.failures.total").counter());
    assertNotNull(Metrics.globalRegistry.find("rate.limiting.metrics.validation.latency").timer());
    assertNotNull(Metrics.globalRegistry.find("rate.limiting.metrics.permits.requested").summary());
    assertNotNull(Metrics.globalRegistry.find("rate.limiting.metrics.permits.deficit").summary());
  }

  @Test
  void testRecordValidationRequest() {
    rateLimitingMetrics.recordValidationRequest("testLimiter", 5);

    final Counter globalCounter = Metrics.globalRegistry.find("rate.limiting.metrics.validation.requests.total").counter();
    assertEquals(1.0, globalCounter.count());

    final DistributionSummary permitsSummary = Metrics.globalRegistry.find("rate.limiting.metrics.permits.requested").summary();
    assertEquals(1, permitsSummary.count());
    assertEquals(5.0, permitsSummary.totalAmount());
  }

  @Test
  void testRecordValidationFailure() {
    final Duration retryAfter = Duration.ofMinutes(2);
    rateLimitingMetrics.recordValidationFailure("testLimiter", 3, retryAfter);

    final Counter globalCounter = Metrics.globalRegistry.find("rate.limiting.metrics.validation.failures.total").counter();
    assertEquals(1.0, globalCounter.count());

    final DistributionSummary deficitSummary = Metrics.globalRegistry.find("rate.limiting.metrics.permits.deficit").summary();
    assertEquals(1, deficitSummary.count());
    assertEquals(3.0, deficitSummary.totalAmount());

    final DistributionSummary retryAfterSummary = Metrics.globalRegistry.find("rate.limiting.metrics.retry.after.duration").summary();
    assertEquals(1, retryAfterSummary.count());
    assertEquals(retryAfter.toMillis(), retryAfterSummary.totalAmount());
  }

  @Test
  void testRecordRedisFailure() {
    rateLimitingMetrics.recordRedisFailure("testLimiter", new RuntimeException("Redis error"));

    final Counter redisFailuresCounter = Metrics.globalRegistry.find("rate.limiting.metrics.redis.failures.total").counter();
    assertEquals(1.0, redisFailuresCounter.count());
  }

  @Test
  void testRecordFailOpenActivation() {
    rateLimitingMetrics.recordFailOpenActivation("testLimiter");

    final Counter failOpenCounter = Metrics.globalRegistry.find("rate.limiting.metrics.failopen.activations.total").counter();
    assertEquals(1.0, failOpenCounter.count());
  }

  @Test
  void testRecordSuspiciousPattern() {
    rateLimitingMetrics.recordSuspiciousPattern("testLimiter", "burst");

    final Counter suspiciousCounter = Metrics.globalRegistry.find("rate.limiting.metrics.patterns.suspicious.total").counter();
    assertEquals(1.0, suspiciousCounter.count());
  }

  @Test
  void testRecordBurstDetection() {
    rateLimitingMetrics.recordBurstDetection("testLimiter", 10);

    final Counter burstCounter = Metrics.globalRegistry.find("rate.limiting.metrics.bursts.detected.total").counter();
    assertEquals(1.0, burstCounter.count());
  }

  @Test
  void testValidationTimer() {
    final Timer.Sample sample = rateLimitingMetrics.startValidationTimer();
    
    // Simulate some work
    try {
      Thread.sleep(10);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    
    sample.stop();

    final Timer validationTimer = Metrics.globalRegistry.find("rate.limiting.metrics.validation.latency").timer();
    assertEquals(1, validationTimer.count());
    assertTrue(validationTimer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) > 0);
  }

  @Test
  void testRedisOperationTimer() {
    final Timer.Sample sample = rateLimitingMetrics.startRedisOperationTimer();
    
    // Simulate some work
    try {
      Thread.sleep(5);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    
    sample.stop();

    final Timer redisTimer = Metrics.globalRegistry.find("rate.limiting.metrics.redis.operation.latency").timer();
    assertEquals(1, redisTimer.count());
    assertTrue(redisTimer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) > 0);
  }

  @Test
  void testRateLimiterSpecificMetrics() {
    final RateLimitingMetrics.RateLimiterMetrics limiterMetrics = rateLimitingMetrics.forRateLimiter("testLimiter");

    limiterMetrics.recordValidationRequest(3);
    limiterMetrics.recordValidationFailure(2, Duration.ofMinutes(1));

    // Check rate limiter specific counters
    final Counter limiterRequests = Metrics.globalRegistry
        .find("rate.limiting.metrics.validation.requests")
        .tag("rateLimiter", "testLimiter")
        .counter();
    assertEquals(1.0, limiterRequests.count());

    final Counter limiterFailures = Metrics.globalRegistry
        .find("rate.limiting.metrics.validation.failures")
        .tag("rateLimiter", "testLimiter")
        .counter();
    assertEquals(1.0, limiterFailures.count());
  }

  @Test
  void testActiveKeysGauge() {
    final RateLimitingMetrics.RateLimiterMetrics limiterMetrics = rateLimitingMetrics.forRateLimiter("testLimiter");

    limiterMetrics.incrementActiveKeys();
    limiterMetrics.incrementActiveKeys();

    final Gauge activeKeysGauge = Metrics.globalRegistry
        .find("rate.limiting.metrics.keys.active")
        .tag("rateLimiter", "testLimiter")
        .gauge();
    
    assertEquals(2.0, activeKeysGauge.value());

    limiterMetrics.decrementActiveKeys();
    assertEquals(1.0, activeKeysGauge.value());
  }

  @Test
  void testProcessedKeysGauge() {
    final RateLimitingMetrics.RateLimiterMetrics limiterMetrics = rateLimitingMetrics.forRateLimiter("testLimiter");

    limiterMetrics.recordValidationRequest(1);
    limiterMetrics.recordValidationRequest(1);
    limiterMetrics.recordValidationRequest(1);

    final Gauge processedKeysGauge = Metrics.globalRegistry
        .find("rate.limiting.metrics.keys.processed.total")
        .tag("rateLimiter", "testLimiter")
        .gauge();
    
    assertEquals(3.0, processedKeysGauge.value());
  }

  @Test
  void testRateLimiterMetricsTimer() {
    final RateLimitingMetrics.RateLimiterMetrics limiterMetrics = rateLimitingMetrics.forRateLimiter("testLimiter");

    final Timer.Sample sample = limiterMetrics.startValidationTimer();
    
    // Simulate some work
    try {
      Thread.sleep(5);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    
    sample.stop();

    final Timer limiterTimer = Metrics.globalRegistry
        .find("rate.limiting.metrics.validation.latency")
        .tag("rateLimiter", "testLimiter")
        .timer();
    
    assertEquals(1, limiterTimer.count());
    assertTrue(limiterTimer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) > 0);
  }

  @Test
  void testMultipleRateLimiters() {
    final RateLimitingMetrics.RateLimiterMetrics limiter1 = rateLimitingMetrics.forRateLimiter("limiter1");
    final RateLimitingMetrics.RateLimiterMetrics limiter2 = rateLimitingMetrics.forRateLimiter("limiter2");

    limiter1.recordValidationRequest(5);
    limiter2.recordValidationRequest(3);

    final Counter limiter1Counter = Metrics.globalRegistry
        .find("rate.limiting.metrics.validation.requests")
        .tag("rateLimiter", "limiter1")
        .counter();
    assertEquals(1.0, limiter1Counter.count());

    final Counter limiter2Counter = Metrics.globalRegistry
        .find("rate.limiting.metrics.validation.requests")
        .tag("rateLimiter", "limiter2")
        .counter();
    assertEquals(1.0, limiter2Counter.count());

    // Global counter should have both
    final Counter globalCounter = Metrics.globalRegistry
        .find("rate.limiting.metrics.validation.requests.total")
        .counter();
    assertEquals(2.0, globalCounter.count());
  }

  private void assertTrue(boolean condition) {
    if (!condition) {
      throw new AssertionError("Expected condition to be true");
    }
  }
}