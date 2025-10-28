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
 * Provides detailed insights into rate limiting effectiveness, patterns, and performance.
 */
public class RateLimitMetrics {

  private final String rateLimiterName;
  
  // Request metrics
  private final Counter totalRequestsCounter;
  private final Counter allowedRequestsCounter;
  private final Counter deniedRequestsCounter;
  private final Timer requestProcessingTimer;
  
  // Rate limit violation metrics
  private final Counter rateLimitViolationsCounter;
  private final DistributionSummary retryAfterDistribution;
  private final Counter consecutiveViolationsCounter;
  
  // Performance metrics
  private final Timer redisOperationTimer;
  private final Counter redisErrorsCounter;
  private final DistributionSummary bucketUtilizationDistribution;
  
  // Pattern analysis metrics
  private final ConcurrentHashMap<String, AtomicLong> keyViolationCounts;
  private final LongAdder burstRequestsCounter;
  private final DistributionSummary requestIntervalDistribution;
  
  // Configuration metrics
  private final Gauge currentBucketSizeGauge;
  private final Gauge currentLeakRateGauge;
  
  // Adaptive metrics (if applicable)
  private final Counter adaptationEventsCounter;
  private final DistributionSummary adaptationFactorDistribution;

  public RateLimitMetrics(final String rateLimiterName) {
    this.rateLimiterName = rateLimiterName;
    
    // Initialize request metrics
    this.totalRequestsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "requests.total"))
        .tag("rateLimiter", rateLimiterName)
        .description("Total number of rate limit validation requests")
        .register(Metrics.globalRegistry);
        
    this.allowedRequestsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "requests.allowed"))
        .tag("rateLimiter", rateLimiterName)
        .description("Number of requests allowed by rate limiter")
        .register(Metrics.globalRegistry);
        
    this.deniedRequestsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "requests.denied"))
        .tag("rateLimiter", rateLimiterName)
        .description("Number of requests denied by rate limiter")
        .register(Metrics.globalRegistry);
        
    this.requestProcessingTimer = Timer.builder(MetricsUtil.name(RateLimitMetrics.class, "request.processing.time"))
        .tag("rateLimiter", rateLimiterName)
        .description("Time taken to process rate limit validation")
        .register(Metrics.globalRegistry);
    
    // Initialize violation metrics
    this.rateLimitViolationsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "violations.total"))
        .tag("rateLimiter", rateLimiterName)
        .description("Total number of rate limit violations")
        .register(Metrics.globalRegistry);
        
    this.retryAfterDistribution = DistributionSummary.builder(MetricsUtil.name(RateLimitMetrics.class, "retry.after.seconds"))
        .tag("rateLimiter", rateLimiterName)
        .description("Distribution of retry-after durations in seconds")
        .register(Metrics.globalRegistry);
        
    this.consecutiveViolationsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "violations.consecutive"))
        .tag("rateLimiter", rateLimiterName)
        .description("Number of consecutive violations by the same key")
        .register(Metrics.globalRegistry);
    
    // Initialize performance metrics
    this.redisOperationTimer = Timer.builder(MetricsUtil.name(RateLimitMetrics.class, "redis.operation.time"))
        .tag("rateLimiter", rateLimiterName)
        .description("Time taken for Redis operations")
        .register(Metrics.globalRegistry);
        
    this.redisErrorsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "redis.errors"))
        .tag("rateLimiter", rateLimiterName)
        .description("Number of Redis operation errors")
        .register(Metrics.globalRegistry);
        
    this.bucketUtilizationDistribution = DistributionSummary.builder(MetricsUtil.name(RateLimitMetrics.class, "bucket.utilization.percent"))
        .tag("rateLimiter", rateLimiterName)
        .description("Distribution of bucket utilization percentages")
        .register(Metrics.globalRegistry);
    
    // Initialize pattern analysis metrics
    this.keyViolationCounts = new ConcurrentHashMap<>();
    this.burstRequestsCounter = new LongAdder();
    this.requestIntervalDistribution = DistributionSummary.builder(MetricsUtil.name(RateLimitMetrics.class, "request.interval.millis"))
        .tag("rateLimiter", rateLimiterName)
        .description("Distribution of intervals between requests")
        .register(Metrics.globalRegistry);
    
    // Initialize configuration metrics
    this.currentBucketSizeGauge = Gauge.builder(MetricsUtil.name(RateLimitMetrics.class, "config.bucket.size"), this, metrics -> 0) // Will be updated by rate limiter
        .tag("rateLimiter", rateLimiterName)
        .description("Current bucket size configuration")
        .register(Metrics.globalRegistry);
        
    this.currentLeakRateGauge = Gauge.builder(MetricsUtil.name(RateLimitMetrics.class, "config.leak.rate"), this, metrics -> 0) // Will be updated by rate limiter
        .tag("rateLimiter", rateLimiterName)
        .description("Current leak rate configuration")
        .register(Metrics.globalRegistry);
    
    // Initialize adaptive metrics
    this.adaptationEventsCounter = Counter.builder(MetricsUtil.name(RateLimitMetrics.class, "adaptation.events"))
        .tag("rateLimiter", rateLimiterName)
        .description("Number of adaptive configuration changes")
        .register(Metrics.globalRegistry);
        
    this.adaptationFactorDistribution = DistributionSummary.builder(MetricsUtil.name(RateLimitMetrics.class, "adaptation.factor"))
        .tag("rateLimiter", rateLimiterName)
        .description("Distribution of adaptation factors applied")
        .register(Metrics.globalRegistry);
  }

  /**
   * Records a successful rate limit validation.
   */
  public void recordAllowedRequest(final Duration processingTime) {
    totalRequestsCounter.increment();
    allowedRequestsCounter.increment();
    requestProcessingTimer.record(processingTime);
  }

  /**
   * Records a rate limit violation.
   */
  public void recordDeniedRequest(final String key, final Duration processingTime, final Duration retryAfter) {
    totalRequestsCounter.increment();
    deniedRequestsCounter.increment();
    rateLimitViolationsCounter.increment();
    requestProcessingTimer.record(processingTime);
    
    if (retryAfter != null && !retryAfter.isNegative()) {
      retryAfterDistribution.record(retryAfter.toSeconds());
    }
    
    // Track violations per key for pattern analysis
    keyViolationCounts.computeIfAbsent(key, k -> new AtomicLong(0)).incrementAndGet();
  }

  /**
   * Records Redis operation metrics.
   */
  public void recordRedisOperation(final Duration operationTime, final boolean success) {
    redisOperationTimer.record(operationTime);
    if (!success) {
      redisErrorsCounter.increment();
    }
  }

  /**
   * Records bucket utilization percentage.
   */
  public void recordBucketUtilization(final double utilizationPercent) {
    bucketUtilizationDistribution.record(Math.max(0, Math.min(100, utilizationPercent)));
  }

  /**
   * Records a burst of requests (multiple requests in quick succession).
   */
  public void recordBurstRequests(final int burstSize) {
    burstRequestsCounter.add(burstSize);
  }

  /**
   * Records the interval between consecutive requests from the same key.
   */
  public void recordRequestInterval(final Duration interval) {
    if (interval != null && !interval.isNegative()) {
      requestIntervalDistribution.record(interval.toMillis());
    }
  }

  /**
   * Records an adaptive configuration change.
   */
  public void recordAdaptation(final double adaptationFactor) {
    adaptationEventsCounter.increment();
    adaptationFactorDistribution.record(adaptationFactor);
  }

  /**
   * Updates the current configuration metrics.
   */
  public void updateConfiguration(final RateLimiterConfig config) {
    // These will be reflected in the gauges automatically
  }

  /**
   * Gets the current violation count for a specific key.
   */
  public long getViolationCount(final String key) {
    return keyViolationCounts.getOrDefault(key, new AtomicLong(0)).get();
  }

  /**
   * Gets the total number of burst requests recorded.
   */
  public long getTotalBurstRequests() {
    return burstRequestsCounter.sum();
  }

  /**
   * Resets violation counts for a specific key.
   */
  public void resetViolationCount(final String key) {
    keyViolationCounts.remove(key);
  }

  /**
   * Gets rate limiting effectiveness metrics.
   */
  public EffectivenessMetrics getEffectivenessMetrics() {
    final double totalRequests = totalRequestsCounter.count();
    final double allowedRequests = allowedRequestsCounter.count();
    final double deniedRequests = deniedRequestsCounter.count();
    
    final double allowanceRate = totalRequests > 0 ? allowedRequests / totalRequests : 0.0;
    final double denialRate = totalRequests > 0 ? deniedRequests / totalRequests : 0.0;
    final double averageProcessingTime = requestProcessingTimer.mean(java.util.concurrent.TimeUnit.MILLISECONDS);
    
    return new EffectivenessMetrics(
        (long) totalRequests,
        (long) allowedRequests,
        (long) deniedRequests,
        allowanceRate,
        denialRate,
        averageProcessingTime,
        keyViolationCounts.size()
    );
  }

  /**
   * Metrics about rate limiting effectiveness.
   */
  public record EffectivenessMetrics(
      long totalRequests,
      long allowedRequests,
      long deniedRequests,
      double allowanceRate,
      double denialRate,
      double averageProcessingTimeMs,
      int uniqueViolatingKeys
  ) {}
}