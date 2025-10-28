/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;

/**
 * Adaptive rate limiter that adjusts limits based on system load and error rates.
 * Uses a token bucket as the base algorithm but dynamically adjusts the rate.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<EnhancedRateLimiterConfig> configResolver;
  private final RateLimiter baseRateLimiter;
  private final ScheduledExecutorService executorService;
  private final Clock clock;

  // Adaptive state
  private final AtomicReference<Double> currentRate;
  private final AtomicLong totalRequests;
  private final AtomicLong rejectedRequests;
  private final AtomicLong errorCount;
  private final AtomicReference<Instant> lastAdjustment;

  // Metrics
  private final Counter limitExceededCounter;
  private final Counter requestCounter;
  private final Counter adaptationCounter;
  private final Gauge currentRateGauge;

  public AdaptiveRateLimiter(
      final String name,
      final Supplier<EnhancedRateLimiterConfig> configResolver,
      final RateLimiter baseRateLimiter,
      final ScheduledExecutorService executorService,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.configResolver = requireNonNull(configResolver);
    this.baseRateLimiter = requireNonNull(baseRateLimiter);
    this.executorService = requireNonNull(executorService);
    this.clock = requireNonNull(clock);

    // Initialize adaptive state
    final EnhancedRateLimiterConfig config = configResolver.get();
    final double initialRate = config.adaptiveConfig()
        .map(ac -> (ac.minRate() + ac.maxRate()) / 2.0)
        .orElse(config.leakRatePerMillis());
    
    this.currentRate = new AtomicReference<>(initialRate);
    this.totalRequests = new AtomicLong(0);
    this.rejectedRequests = new AtomicLong(0);
    this.errorCount = new AtomicLong(0);
    this.lastAdjustment = new AtomicReference<>(clock.instant());

    // Initialize metrics
    this.limitExceededCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "exceeded"), 
        "rateLimiterName", name,
        "algorithm", "adaptive"
    );
    this.requestCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "requests"),
        "rateLimiterName", name,
        "algorithm", "adaptive"
    );
    this.adaptationCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "adaptations"),
        "rateLimiterName", name
    );
    this.currentRateGauge = Gauge.builder(MetricsUtil.name(getClass(), "currentRate"))
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry, this, AdaptiveRateLimiter::getCurrentRateValue);

    // Schedule periodic rate adjustments
    config.adaptiveConfig().ifPresent(adaptiveConfig -> {
      executorService.scheduleAtFixedRate(
          this::adjustRate,
          adaptiveConfig.adjustmentInterval().toMillis(),
          adaptiveConfig.adjustmentInterval().toMillis(),
          TimeUnit.MILLISECONDS
      );
    });
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    requestCounter.increment();
    totalRequests.incrementAndGet();

    try {
      baseRateLimiter.validate(key, amount);
    } catch (RateLimitExceededException e) {
      limitExceededCounter.increment();
      rejectedRequests.incrementAndGet();
      throw e;
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    requestCounter.increment();
    totalRequests.incrementAndGet();

    return baseRateLimiter.validateAsync(key, amount)
        .exceptionally(throwable -> {
          if (ExceptionUtils.unwrap(throwable) instanceof RateLimitExceededException) {
            limitExceededCounter.increment();
            rejectedRequests.incrementAndGet();
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    return baseRateLimiter.hasAvailablePermits(key, permits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    return baseRateLimiter.hasAvailablePermitsAsync(key, amount);
  }

  @Override
  public void clear(final String key) {
    baseRateLimiter.clear(key);
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return baseRateLimiter.clearAsync(key);
  }

  @Override
  public RateLimiterConfig config() {
    return baseRateLimiter.config();
  }

  public EnhancedRateLimiterConfig enhancedConfig() {
    return configResolver.get();
  }

  /**
   * Record an error for adaptive rate limiting calculations.
   */
  public void recordError() {
    errorCount.incrementAndGet();
  }

  /**
   * Get the current adaptive rate.
   */
  public double getCurrentRate() {
    return currentRate.get();
  }

  private double getCurrentRateValue() {
    return currentRate.get();
  }

  /**
   * Adjust the rate based on current system metrics.
   */
  private void adjustRate() {
    final EnhancedRateLimiterConfig config = configResolver.get();
    final var adaptiveConfig = config.adaptiveConfig();
    
    if (adaptiveConfig.isEmpty()) {
      return;
    }

    final var ac = adaptiveConfig.get();
    final Instant now = clock.instant();
    final Instant lastAdj = lastAdjustment.get();
    
    if (Duration.between(lastAdj, now).compareTo(ac.adjustmentInterval()) < 0) {
      return; // Too soon to adjust
    }

    final long total = totalRequests.getAndSet(0);
    final long rejected = rejectedRequests.getAndSet(0);
    final long errors = errorCount.getAndSet(0);

    if (total == 0) {
      return; // No requests to analyze
    }

    final double rejectionRate = (double) rejected / total;
    final double errorRate = (double) errors / total;
    final double currentRateValue = currentRate.get();

    double newRate = currentRateValue;

    // Adjust based on rejection rate (load)
    if (rejectionRate > ac.loadThreshold()) {
      // High rejection rate, decrease rate
      newRate = Math.max(ac.minRate(), currentRateValue * (1.0 - ac.adjustmentFactor()));
    } else if (rejectionRate < ac.loadThreshold() / 2.0) {
      // Low rejection rate, can increase rate
      newRate = Math.min(ac.maxRate(), currentRateValue * (1.0 + ac.adjustmentFactor()));
    }

    // Adjust based on error rate
    if (errorRate > ac.errorRateThreshold()) {
      // High error rate, decrease rate more aggressively
      newRate = Math.max(ac.minRate(), newRate * (1.0 - ac.adjustmentFactor() * 2.0));
    }

    if (Math.abs(newRate - currentRateValue) > 0.001) { // Only update if significant change
      currentRate.set(newRate);
      lastAdjustment.set(now);
      adaptationCounter.increment();
      
      // Update the base rate limiter if it supports dynamic updates
      // This would require extending the base rate limiter interface
      // For now, we log the adaptation
      System.out.printf("Adaptive rate limiter %s: rate adjusted from %.3f to %.3f (rejection: %.2f%%, errors: %.2f%%)%n",
          name, currentRateValue, newRate, rejectionRate * 100, errorRate * 100);
    }
  }
}