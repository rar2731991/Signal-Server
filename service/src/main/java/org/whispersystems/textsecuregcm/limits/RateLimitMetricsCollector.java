/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * Comprehensive metrics collector for rate limiting operations.
 * Provides detailed insights into rate limiting behavior, performance, and patterns.
 */
public class RateLimitMetricsCollector {

  private static final Logger logger = LoggerFactory.getLogger(RateLimitMetricsCollector.class);

  private final Clock clock;
  private final ConcurrentMap<String, RateLimiterMetrics> limiterMetrics;
  private final ScheduledExecutorService metricsExecutor;

  // Global metrics
  private final Counter totalValidations;
  private final Counter totalExceeded;
  private final Counter totalCleared;
  private final Timer validationLatency;
  private final DistributionSummary requestSizes;

  public RateLimitMetricsCollector(final Clock clock, final ScheduledExecutorService metricsExecutor) {
    this.clock = requireNonNull(clock);
    this.metricsExecutor = requireNonNull(metricsExecutor);
    this.limiterMetrics = new ConcurrentHashMap<>();

    // Initialize global metrics
    this.totalValidations = Counter.builder(MetricsUtil.name(getClass(), "validations", "total"))
        .description("Total number of rate limit validations across all limiters")
        .register(Metrics.globalRegistry);

    this.totalExceeded = Counter.builder(MetricsUtil.name(getClass(), "exceeded", "total"))
        .description("Total number of rate limit violations across all limiters")
        .register(Metrics.globalRegistry);

    this.totalCleared = Counter.builder(MetricsUtil.name(getClass(), "cleared", "total"))
        .description("Total number of rate limit clears across all limiters")
        .register(Metrics.globalRegistry);

    this.validationLatency = Timer.builder(MetricsUtil.name(getClass(), "validation", "latency"))
        .description("Latency of rate limit validation operations")
        .register(Metrics.globalRegistry);

    this.requestSizes = DistributionSummary.builder(MetricsUtil.name(getClass(), "request", "size"))
        .description("Distribution of rate limit request sizes")
        .register(Metrics.globalRegistry);

    // Schedule periodic metrics reporting
    metricsExecutor.scheduleAtFixedRate(this::reportPeriodicMetrics, 1, 1, TimeUnit.MINUTES);

    logger.info("Initialized RateLimitMetricsCollector");
  }

  /**
   * Records a successful rate limit validation.
   *
   * @param limiterName the name of the rate limiter
   * @param key the rate limiting key
   * @param amount the number of permits requested
   * @param latency the validation latency
   */
  public void recordValidation(final String limiterName, final String key, final int amount, final Duration latency) {
    totalValidations.increment();
    requestSizes.record(amount);
    validationLatency.record(latency);

    final RateLimiterMetrics metrics = getLimiterMetrics(limiterName);
    metrics.recordValidation(amount, latency);
  }

  /**
   * Records a rate limit violation.
   *
   * @param limiterName the name of the rate limiter
   * @param key the rate limiting key
   * @param amount the number of permits requested
   * @param retryAfter the suggested retry duration
   */
  public void recordExceeded(final String limiterName, final String key, final int amount, final Duration retryAfter) {
    totalExceeded.increment();

    final RateLimiterMetrics metrics = getLimiterMetrics(limiterName);
    metrics.recordExceeded(amount, retryAfter);
  }

  /**
   * Records a rate limit clear operation.
   *
   * @param limiterName the name of the rate limiter
   * @param key the rate limiting key
   */
  public void recordClear(final String limiterName, final String key) {
    totalCleared.increment();

    final RateLimiterMetrics metrics = getLimiterMetrics(limiterName);
    metrics.recordClear();
  }

  /**
   * Records Redis operation metrics.
   *
   * @param limiterName the name of the rate limiter
   * @param operation the Redis operation type
   * @param latency the operation latency
   * @param success whether the operation was successful
   */
  public void recordRedisOperation(final String limiterName, final String operation, 
                                  final Duration latency, final boolean success) {
    final RateLimiterMetrics metrics = getLimiterMetrics(limiterName);
    metrics.recordRedisOperation(operation, latency, success);
  }

  /**
   * Gets or creates metrics for a specific rate limiter.
   *
   * @param limiterName the name of the rate limiter
   * @return the metrics object for the limiter
   */
  private RateLimiterMetrics getLimiterMetrics(final String limiterName) {
    return limiterMetrics.computeIfAbsent(limiterName, name -> new RateLimiterMetrics(name, clock));
  }

  /**
   * Reports periodic metrics and statistics.
   */
  private void reportPeriodicMetrics() {
    try {
      final long totalLimiters = limiterMetrics.size();
      logger.debug("Rate limiting metrics summary: {} active limiters", totalLimiters);

      // Log top violators
      limiterMetrics.entrySet().stream()
          .sorted((e1, e2) -> Long.compare(e2.getValue().getExceededCount(), e1.getValue().getExceededCount()))
          .limit(5)
          .forEach(entry -> {
            final String name = entry.getKey();
            final RateLimiterMetrics metrics = entry.getValue();
            if (metrics.getExceededCount() > 0) {
              logger.info("Rate limiter '{}' exceeded {} times in last period", name, metrics.getExceededCount());
            }
          });
    } catch (final Exception e) {
      logger.warn("Failed to report periodic rate limiting metrics", e);
    }
  }

  /**
   * Metrics for an individual rate limiter.
   */
  private static class RateLimiterMetrics {
    private final String limiterName;
    private final Clock clock;

    // Counters
    private final Counter validations;
    private final Counter exceeded;
    private final Counter cleared;
    private final LongAdder exceededCount;

    // Timers and distributions
    private final Timer validationLatency;
    private final Timer redisLatency;
    private final DistributionSummary requestSizes;
    private final DistributionSummary retryAfterDurations;

    // Redis operation metrics
    private final Counter redisOperations;
    private final Counter redisFailures;

    // Rate and efficiency metrics
    private final AtomicLong lastResetTime;
    private final LongAdder validationsSinceReset;
    private final LongAdder exceededSinceReset;

    RateLimiterMetrics(final String limiterName, final Clock clock) {
      this.limiterName = limiterName;
      this.clock = clock;
      this.exceededCount = new LongAdder();
      this.lastResetTime = new AtomicLong(clock.millis());
      this.validationsSinceReset = new LongAdder();
      this.exceededSinceReset = new LongAdder();

      // Initialize metrics
      this.validations = Counter.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "validations"))
          .description("Number of rate limit validations")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.exceeded = Counter.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "exceeded"))
          .description("Number of rate limit violations")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.cleared = Counter.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "cleared"))
          .description("Number of rate limit clears")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.validationLatency = Timer.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "validation", "latency"))
          .description("Latency of rate limit validation operations")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.redisLatency = Timer.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "redis", "latency"))
          .description("Latency of Redis operations for rate limiting")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.requestSizes = DistributionSummary.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "request", "size"))
          .description("Distribution of rate limit request sizes")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.retryAfterDurations = DistributionSummary.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "retryAfter", "duration"))
          .description("Distribution of retry-after durations")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.redisOperations = Counter.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "redis", "operations"))
          .description("Number of Redis operations")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      this.redisFailures = Counter.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "redis", "failures"))
          .description("Number of Redis operation failures")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry);

      // Register gauges for rates
      Gauge.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "violation", "rate"))
          .description("Rate of rate limit violations (violations per validation)")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry, this, RateLimiterMetrics::getViolationRate);

      Gauge.builder(MetricsUtil.name(RateLimitMetricsCollector.class, "efficiency"))
          .description("Rate limiting efficiency (successful validations / total validations)")
          .tag("rateLimiterName", limiterName)
          .register(Metrics.globalRegistry, this, RateLimiterMetrics::getEfficiency);
    }

    void recordValidation(final int amount, final Duration latency) {
      validations.increment();
      validationLatency.record(latency);
      requestSizes.record(amount);
      validationsSinceReset.increment();
    }

    void recordExceeded(final int amount, final Duration retryAfter) {
      exceeded.increment();
      exceededCount.increment();
      exceededSinceReset.increment();
      requestSizes.record(amount);
      retryAfterDurations.record(retryAfter.toMillis());
    }

    void recordClear() {
      cleared.increment();
    }

    void recordRedisOperation(final String operation, final Duration latency, final boolean success) {
      redisOperations.increment();
      redisLatency.record(latency);
      if (!success) {
        redisFailures.increment();
      }
    }

    long getExceededCount() {
      return exceededCount.sum();
    }

    double getViolationRate() {
      final long validationCount = validationsSinceReset.sum();
      final long exceededCount = exceededSinceReset.sum();
      
      if (validationCount == 0) {
        return 0.0;
      }
      
      return (double) exceededCount / validationCount;
    }

    double getEfficiency() {
      final long validationCount = validationsSinceReset.sum();
      final long exceededCount = exceededSinceReset.sum();
      
      if (validationCount == 0) {
        return 1.0; // Perfect efficiency when no validations
      }
      
      return (double) (validationCount - exceededCount) / validationCount;
    }
  }
}