/*
 * Copyright 2023 Signal Messenger, LLC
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
import java.util.concurrent.atomic.LongAdder;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * Enhanced metrics collection for rate limiting operations.
 * Provides detailed insights into rate limiting behavior and performance.
 */
public class RateLimitMetrics {

  private final String rateLimiterName;
  private final String algorithm;
  
  // Core metrics
  private final Counter requestsTotal;
  private final Counter violationsTotal;
  private final Counter errorsTotal;
  private final Timer validationLatency;
  private final DistributionSummary requestSize;
  
  // Utilization metrics
  private final AtomicLong currentUtilization = new AtomicLong(0);
  private final AtomicLong peakUtilization = new AtomicLong(0);
  private final LongAdder totalPermitsConsumed = new LongAdder();
  
  // Pattern analysis
  private final ConcurrentHashMap<String, LongAdder> violationsByKey = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, LongAdder> requestsByKey = new ConcurrentHashMap<>();
  
  // Time-based metrics
  private final LongAdder violationsLastHour = new LongAdder();
  private final LongAdder requestsLastHour = new LongAdder();
  private volatile long lastHourReset = System.currentTimeMillis();

  public RateLimitMetrics(final String rateLimiterName, final String algorithm) {
    this.rateLimiterName = rateLimiterName;
    this.algorithm = algorithm;
    
    // Initialize core metrics
    this.requestsTotal = Metrics.counter(
        MetricsUtil.name(RateLimitMetrics.class, "requests", "total"),
        "rateLimiter", rateLimiterName,
        "algorithm", algorithm
    );
    
    this.violationsTotal = Metrics.counter(
        MetricsUtil.name(RateLimitMetrics.class, "violations", "total"),
        "rateLimiter", rateLimiterName,
        "algorithm", algorithm
    );
    
    this.errorsTotal = Metrics.counter(
        MetricsUtil.name(RateLimitMetrics.class, "errors", "total"),
        "rateLimiter", rateLimiterName,
        "algorithm", algorithm
    );
    
    this.validationLatency = Timer.builder(MetricsUtil.name(RateLimitMetrics.class, "validation", "latency"))
        .tag("rateLimiter", rateLimiterName)
        .tag("algorithm", algorithm)
        .register(Metrics.globalRegistry);
    
    this.requestSize = DistributionSummary.builder(MetricsUtil.name(RateLimitMetrics.class, "request", "size"))
        .tag("rateLimiter", rateLimiterName)
        .tag("algorithm", algorithm)
        .register(Metrics.globalRegistry);
    
    // Initialize utilization gauges
    Gauge.builder(MetricsUtil.name(RateLimitMetrics.class, "utilization", "current"))
        .tag("rateLimiter", rateLimiterName)
        .tag("algorithm", algorithm)
        .register(Metrics.globalRegistry, this, RateLimitMetrics::getCurrentUtilization);
    
    Gauge.builder(MetricsUtil.name(RateLimitMetrics.class, "utilization", "peak"))
        .tag("rateLimiter", rateLimiterName)
        .tag("algorithm", algorithm)
        .register(Metrics.globalRegistry, this, RateLimitMetrics::getPeakUtilization);
    
    Gauge.builder(MetricsUtil.name(RateLimitMetrics.class, "violation", "rate"))
        .tag("rateLimiter", rateLimiterName)
        .tag("algorithm", algorithm)
        .register(Metrics.globalRegistry, this, RateLimitMetrics::getViolationRate);
  }

  /**
   * Record a successful rate limit validation.
   */
  public void recordRequest(final String key, final int amount, final Duration latency) {
    requestsTotal.increment();
    requestSize.record(amount);
    validationLatency.record(latency);
    totalPermitsConsumed.add(amount);
    
    // Track per-key statistics
    requestsByKey.computeIfAbsent(key, k -> new LongAdder()).increment();
    
    // Update hourly counters
    updateHourlyCounters();
    requestsLastHour.increment();
  }

  /**
   * Record a rate limit violation.
   */
  public void recordViolation(final String key, final int rejectedAmount, final Duration retryAfter) {
    violationsTotal.increment();
    
    // Track per-key violations
    violationsByKey.computeIfAbsent(key, k -> new LongAdder()).increment();
    
    // Update hourly counters
    updateHourlyCounters();
    violationsLastHour.increment();
  }

  /**
   * Record an error during rate limit validation.
   */
  public void recordError(final String key, final Throwable error) {
    errorsTotal.increment();
  }

  /**
   * Update current utilization (percentage of capacity used).
   */
  public void updateUtilization(final long used, final long capacity) {
    if (capacity > 0) {
      final long utilization = (used * 100) / capacity;
      currentUtilization.set(utilization);
      
      // Update peak utilization
      peakUtilization.updateAndGet(current -> Math.max(current, utilization));
    }
  }

  /**
   * Get current utilization percentage.
   */
  public double getCurrentUtilization() {
    return currentUtilization.get();
  }

  /**
   * Get peak utilization percentage.
   */
  public double getPeakUtilization() {
    return peakUtilization.get();
  }

  /**
   * Get current violation rate (violations per request).
   */
  public double getViolationRate() {
    updateHourlyCounters();
    final long requests = requestsLastHour.sum();
    final long violations = violationsLastHour.sum();
    
    if (requests == 0) {
      return 0.0;
    }
    
    return (double) violations / requests;
  }

  /**
   * Get total permits consumed.
   */
  public long getTotalPermitsConsumed() {
    return totalPermitsConsumed.sum();
  }

  /**
   * Get violation count for a specific key.
   */
  public long getViolationsForKey(final String key) {
    return violationsByKey.getOrDefault(key, new LongAdder()).sum();
  }

  /**
   * Get request count for a specific key.
   */
  public long getRequestsForKey(final String key) {
    return requestsByKey.getOrDefault(key, new LongAdder()).sum();
  }

  /**
   * Reset peak utilization.
   */
  public void resetPeakUtilization() {
    peakUtilization.set(0);
  }

  /**
   * Get top violating keys.
   */
  public java.util.List<KeyMetric> getTopViolatingKeys(final int limit) {
    return violationsByKey.entrySet().stream()
        .map(entry -> new KeyMetric(entry.getKey(), entry.getValue().sum()))
        .sorted((a, b) -> Long.compare(b.count(), a.count()))
        .limit(limit)
        .toList();
  }

  /**
   * Get top requesting keys.
   */
  public java.util.List<KeyMetric> getTopRequestingKeys(final int limit) {
    return requestsByKey.entrySet().stream()
        .map(entry -> new KeyMetric(entry.getKey(), entry.getValue().sum()))
        .sorted((a, b) -> Long.compare(b.count(), a.count()))
        .limit(limit)
        .toList();
  }

  private void updateHourlyCounters() {
    final long now = System.currentTimeMillis();
    final long hoursSinceReset = (now - lastHourReset) / (60 * 60 * 1000);
    
    if (hoursSinceReset >= 1) {
      // Reset hourly counters
      violationsLastHour.reset();
      requestsLastHour.reset();
      lastHourReset = now;
    }
  }

  /**
   * Represents a key with its associated metric count.
   */
  public record KeyMetric(String key, long count) {}
}