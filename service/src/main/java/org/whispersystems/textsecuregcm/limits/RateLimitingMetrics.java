/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * Enhanced metrics collection for rate limiting operations.
 * Provides comprehensive monitoring of rate limiting performance, effectiveness, and patterns.
 */
public class RateLimitingMetrics {

  private final ConcurrentHashMap<String, RateLimiterMetrics> rateLimiterMetrics = new ConcurrentHashMap<>();
  
  // Global rate limiting metrics
  private final Counter totalValidationRequests;
  private final Counter totalValidationFailures;
  private final Timer validationLatency;
  private final DistributionSummary requestedPermits;
  private final DistributionSummary deficitPermits;
  
  // System health metrics
  private final Counter redisFailures;
  private final Counter failOpenActivations;
  private final Timer redisOperationLatency;
  
  // Rate limiting effectiveness metrics
  private final Counter suspiciousPatterns;
  private final Counter burstDetections;
  private final DistributionSummary retryAfterDurations;

  public RateLimitingMetrics() {
    this.totalValidationRequests = Metrics.counter(
        MetricsUtil.name(RateLimitingMetrics.class, "validation", "requests", "total"));
    this.totalValidationFailures = Metrics.counter(
        MetricsUtil.name(RateLimitingMetrics.class, "validation", "failures", "total"));
    this.validationLatency = Metrics.timer(
        MetricsUtil.name(RateLimitingMetrics.class, "validation", "latency"));
    this.requestedPermits = DistributionSummary.builder(
        MetricsUtil.name(RateLimitingMetrics.class, "permits", "requested"))
        .description("Distribution of requested permits per validation")
        .register(Metrics.globalRegistry);
    this.deficitPermits = DistributionSummary.builder(
        MetricsUtil.name(RateLimitingMetrics.class, "permits", "deficit"))
        .description("Distribution of deficit permits when rate limited")
        .register(Metrics.globalRegistry);
    
    this.redisFailures = Metrics.counter(
        MetricsUtil.name(RateLimitingMetrics.class, "redis", "failures", "total"));
    this.failOpenActivations = Metrics.counter(
        MetricsUtil.name(RateLimitingMetrics.class, "failopen", "activations", "total"));
    this.redisOperationLatency = Metrics.timer(
        MetricsUtil.name(RateLimitingMetrics.class, "redis", "operation", "latency"));
    
    this.suspiciousPatterns = Metrics.counter(
        MetricsUtil.name(RateLimitingMetrics.class, "patterns", "suspicious", "total"));
    this.burstDetections = Metrics.counter(
        MetricsUtil.name(RateLimitingMetrics.class, "bursts", "detected", "total"));
    this.retryAfterDurations = DistributionSummary.builder(
        MetricsUtil.name(RateLimitingMetrics.class, "retry", "after", "duration"))
        .description("Distribution of retry-after durations in milliseconds")
        .register(Metrics.globalRegistry);
  }

  /**
   * Get or create metrics for a specific rate limiter.
   */
  public RateLimiterMetrics forRateLimiter(String rateLimiterName) {
    return rateLimiterMetrics.computeIfAbsent(rateLimiterName, 
        name -> new RateLimiterMetrics(name));
  }

  /**
   * Record a validation request.
   */
  public void recordValidationRequest(String rateLimiterName, int requestedPermits) {
    totalValidationRequests.increment();
    this.requestedPermits.record(requestedPermits);
    forRateLimiter(rateLimiterName).recordValidationRequest(requestedPermits);
  }

  /**
   * Record a validation failure (rate limit exceeded).
   */
  public void recordValidationFailure(String rateLimiterName, int deficitPermits, Duration retryAfter) {
    totalValidationFailures.increment();
    this.deficitPermits.record(deficitPermits);
    this.retryAfterDurations.record(retryAfter.toMillis());
    forRateLimiter(rateLimiterName).recordValidationFailure(deficitPermits, retryAfter);
  }

  /**
   * Record validation latency.
   */
  public Timer.Sample startValidationTimer() {
    return Timer.start(Metrics.globalRegistry);
  }

  /**
   * Record Redis operation failure.
   */
  public void recordRedisFailure(String rateLimiterName, Throwable cause) {
    redisFailures.increment();
    forRateLimiter(rateLimiterName).recordRedisFailure(cause);
  }

  /**
   * Record fail-open activation.
   */
  public void recordFailOpenActivation(String rateLimiterName) {
    failOpenActivations.increment();
    forRateLimiter(rateLimiterName).recordFailOpenActivation();
  }

  /**
   * Record Redis operation latency.
   */
  public Timer.Sample startRedisOperationTimer() {
    return Timer.start(Metrics.globalRegistry);
  }

  /**
   * Record suspicious pattern detection.
   */
  public void recordSuspiciousPattern(String rateLimiterName, String pattern) {
    suspiciousPatterns.increment();
    forRateLimiter(rateLimiterName).recordSuspiciousPattern(pattern);
  }

  /**
   * Record burst detection.
   */
  public void recordBurstDetection(String rateLimiterName, int burstSize) {
    burstDetections.increment();
    forRateLimiter(rateLimiterName).recordBurstDetection(burstSize);
  }

  /**
   * Metrics for a specific rate limiter.
   */
  public static class RateLimiterMetrics {
    private final String rateLimiterName;
    private final Counter validationRequests;
    private final Counter validationFailures;
    private final Timer validationLatency;
    private final DistributionSummary requestedPermits;
    private final DistributionSummary deficitPermits;
    private final Counter redisFailures;
    private final Counter failOpenActivations;
    private final Counter suspiciousPatterns;
    private final Counter burstDetections;
    private final DistributionSummary retryAfterDurations;
    
    // Current state metrics
    private final AtomicLong currentActiveKeys = new AtomicLong(0);
    private final AtomicLong totalKeysProcessed = new AtomicLong(0);

    public RateLimiterMetrics(String rateLimiterName) {
      this.rateLimiterName = rateLimiterName;
      
      this.validationRequests = Metrics.counter(
          MetricsUtil.name(RateLimitingMetrics.class, "validation", "requests"),
          "rateLimiter", rateLimiterName);
      this.validationFailures = Metrics.counter(
          MetricsUtil.name(RateLimitingMetrics.class, "validation", "failures"),
          "rateLimiter", rateLimiterName);
      this.validationLatency = Metrics.timer(
          MetricsUtil.name(RateLimitingMetrics.class, "validation", "latency"),
          "rateLimiter", rateLimiterName);
      this.requestedPermits = DistributionSummary.builder(
          MetricsUtil.name(RateLimitingMetrics.class, "permits", "requested"))
          .tag("rateLimiter", rateLimiterName)
          .register(Metrics.globalRegistry);
      this.deficitPermits = DistributionSummary.builder(
          MetricsUtil.name(RateLimitingMetrics.class, "permits", "deficit"))
          .tag("rateLimiter", rateLimiterName)
          .register(Metrics.globalRegistry);
      
      this.redisFailures = Metrics.counter(
          MetricsUtil.name(RateLimitingMetrics.class, "redis", "failures"),
          "rateLimiter", rateLimiterName);
      this.failOpenActivations = Metrics.counter(
          MetricsUtil.name(RateLimitingMetrics.class, "failopen", "activations"),
          "rateLimiter", rateLimiterName);
      this.suspiciousPatterns = Metrics.counter(
          MetricsUtil.name(RateLimitingMetrics.class, "patterns", "suspicious"),
          "rateLimiter", rateLimiterName);
      this.burstDetections = Metrics.counter(
          MetricsUtil.name(RateLimitingMetrics.class, "bursts", "detected"),
          "rateLimiter", rateLimiterName);
      this.retryAfterDurations = DistributionSummary.builder(
          MetricsUtil.name(RateLimitingMetrics.class, "retry", "after", "duration"))
          .tag("rateLimiter", rateLimiterName)
          .register(Metrics.globalRegistry);

      // Register gauges for current state
      Gauge.builder(MetricsUtil.name(RateLimitingMetrics.class, "keys", "active"))
          .tag("rateLimiter", rateLimiterName)
          .description("Number of currently active rate limiting keys")
          .register(Metrics.globalRegistry, this, metrics -> metrics.currentActiveKeys.get());
      
      Gauge.builder(MetricsUtil.name(RateLimitingMetrics.class, "keys", "processed", "total"))
          .tag("rateLimiter", rateLimiterName)
          .description("Total number of keys processed by this rate limiter")
          .register(Metrics.globalRegistry, this, metrics -> metrics.totalKeysProcessed.get());
    }

    public void recordValidationRequest(int requestedPermits) {
      validationRequests.increment();
      this.requestedPermits.record(requestedPermits);
      totalKeysProcessed.incrementAndGet();
    }

    public void recordValidationFailure(int deficitPermits, Duration retryAfter) {
      validationFailures.increment();
      this.deficitPermits.record(deficitPermits);
      this.retryAfterDurations.record(retryAfter.toMillis());
    }

    public Timer.Sample startValidationTimer() {
      return Timer.start(validationLatency);
    }

    public void recordRedisFailure(Throwable cause) {
      redisFailures.increment();
    }

    public void recordFailOpenActivation() {
      failOpenActivations.increment();
    }

    public void recordSuspiciousPattern(String pattern) {
      suspiciousPatterns.increment();
    }

    public void recordBurstDetection(int burstSize) {
      burstDetections.increment();
    }

    public void incrementActiveKeys() {
      currentActiveKeys.incrementAndGet();
    }

    public void decrementActiveKeys() {
      currentActiveKeys.decrementAndGet();
    }

    public String getRateLimiterName() {
      return rateLimiterName;
    }
  }
}