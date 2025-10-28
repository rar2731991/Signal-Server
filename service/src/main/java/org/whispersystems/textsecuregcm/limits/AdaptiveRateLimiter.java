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
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * An adaptive rate limiter that dynamically adjusts rate limits based on system load,
 * error rates, and user behavior patterns. This helps maintain system stability
 * during high load while providing better user experience during normal operations.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private final RateLimiter delegate;
  private final String name;
  private final Supplier<RateLimiterConfig> baseConfigResolver;
  private final Clock clock;
  private final ScheduledExecutorService executorService;

  // Adaptive configuration state
  private final AtomicReference<RateLimiterConfig> currentConfig;
  private final AtomicLong lastAdaptationTime;
  private final AtomicLong successfulRequests;
  private final AtomicLong failedRequests;
  private final AtomicLong rateLimitExceeded;

  // Metrics
  private final Counter adaptationCounter;
  private final Gauge currentBucketSizeGauge;
  private final Gauge adaptationFactorGauge;

  // Configuration constants
  private static final Duration ADAPTATION_INTERVAL = Duration.ofMinutes(1);
  private static final double MIN_ADAPTATION_FACTOR = 0.1; // Minimum 10% of base limit
  private static final double MAX_ADAPTATION_FACTOR = 5.0; // Maximum 500% of base limit
  private static final double SUCCESS_RATE_THRESHOLD = 0.95; // 95% success rate threshold
  private static final double LOAD_INCREASE_FACTOR = 1.2;
  private static final double LOAD_DECREASE_FACTOR = 0.8;

  public AdaptiveRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> baseConfigResolver,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService executorService,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.baseConfigResolver = requireNonNull(baseConfigResolver);
    this.clock = requireNonNull(clock);
    this.executorService = requireNonNull(executorService);

    // Initialize with base configuration
    final RateLimiterConfig baseConfig = baseConfigResolver.get();
    this.currentConfig = new AtomicReference<>(baseConfig);
    this.lastAdaptationTime = new AtomicLong(clock.millis());
    this.successfulRequests = new AtomicLong(0);
    this.failedRequests = new AtomicLong(0);
    this.rateLimitExceeded = new AtomicLong(0);

    // Create delegate with dynamic config supplier
    this.delegate = new DynamicRateLimiter(
        name + "_adaptive",
        this.currentConfig::get,
        validateScript,
        cluster,
        executorService,
        clock
    );

    // Initialize metrics
    this.adaptationCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "adaptations"), "rateLimiterName", name);
    this.currentBucketSizeGauge = Gauge.builder(MetricsUtil.name(getClass(), "currentBucketSize"), this, limiter -> limiter.currentConfig.get().bucketSize())
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    this.adaptationFactorGauge = Gauge.builder(MetricsUtil.name(getClass(), "adaptationFactor"), this, limiter -> limiter.getCurrentAdaptationFactor())
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);

    // Schedule periodic adaptation
    executorService.scheduleAtFixedRate(
        this::adaptConfiguration,
        ADAPTATION_INTERVAL.toMillis(),
        ADAPTATION_INTERVAL.toMillis(),
        TimeUnit.MILLISECONDS
    );
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    try {
      delegate.validate(key, amount);
      successfulRequests.incrementAndGet();
    } catch (RateLimitExceededException e) {
      rateLimitExceeded.incrementAndGet();
      throw e;
    } catch (Exception e) {
      failedRequests.incrementAndGet();
      throw e;
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    return delegate.validateAsync(key, amount)
        .whenComplete((result, throwable) -> {
          if (throwable == null) {
            successfulRequests.incrementAndGet();
          } else if (throwable instanceof RateLimitExceededException) {
            rateLimitExceeded.incrementAndGet();
          } else {
            failedRequests.incrementAndGet();
          }
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    return delegate.hasAvailablePermits(key, permits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    return delegate.hasAvailablePermitsAsync(key, amount);
  }

  @Override
  public void clear(final String key) {
    delegate.clear(key);
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return delegate.clearAsync(key);
  }

  @Override
  public RateLimiterConfig config() {
    return currentConfig.get();
  }

  /**
   * Adapts the rate limiter configuration based on recent performance metrics.
   * This method is called periodically to adjust limits based on:
   * - Success rate of requests
   * - Rate limit hit frequency
   * - Overall system performance
   */
  private void adaptConfiguration() {
    final long now = clock.millis();
    final long lastAdaptation = lastAdaptationTime.get();
    
    // Only adapt if enough time has passed
    if (now - lastAdaptation < ADAPTATION_INTERVAL.toMillis()) {
      return;
    }

    final long successful = successfulRequests.getAndSet(0);
    final long failed = failedRequests.getAndSet(0);
    final long rateLimited = rateLimitExceeded.getAndSet(0);
    final long total = successful + failed + rateLimited;

    // Skip adaptation if not enough data
    if (total < 10) {
      return;
    }

    final double successRate = (double) successful / total;
    final double rateLimitRate = (double) rateLimited / total;
    
    final RateLimiterConfig baseConfig = baseConfigResolver.get();
    final RateLimiterConfig current = currentConfig.get();
    
    double adaptationFactor = calculateAdaptationFactor(successRate, rateLimitRate);
    
    // Apply the adaptation factor to the base configuration
    final int newBucketSize = (int) Math.round(baseConfig.bucketSize() * adaptationFactor);
    final RateLimiterConfig newConfig = new RateLimiterConfig(
        Math.max(1, newBucketSize), // Ensure at least 1 permit
        baseConfig.permitRegenerationDuration(),
        baseConfig.failOpen()
    );

    // Only update if there's a meaningful change
    if (Math.abs(newConfig.bucketSize() - current.bucketSize()) > 0) {
      currentConfig.set(newConfig);
      lastAdaptationTime.set(now);
      adaptationCounter.increment();
    }
  }

  /**
   * Calculates the adaptation factor based on system performance metrics.
   */
  private double calculateAdaptationFactor(final double successRate, final double rateLimitRate) {
    double factor = 1.0;

    // Adjust based on success rate
    if (successRate >= SUCCESS_RATE_THRESHOLD && rateLimitRate < 0.05) {
      // High success rate and low rate limiting - increase capacity
      factor *= LOAD_INCREASE_FACTOR;
    } else if (successRate < 0.8 || rateLimitRate > 0.2) {
      // Low success rate or high rate limiting - decrease capacity
      factor *= LOAD_DECREASE_FACTOR;
    }

    // Apply bounds
    return Math.max(MIN_ADAPTATION_FACTOR, Math.min(MAX_ADAPTATION_FACTOR, factor));
  }

  /**
   * Gets the current adaptation factor relative to the base configuration.
   */
  private double getCurrentAdaptationFactor() {
    final RateLimiterConfig baseConfig = baseConfigResolver.get();
    final RateLimiterConfig current = currentConfig.get();
    return (double) current.bucketSize() / baseConfig.bucketSize();
  }

  /**
   * Resets the adaptive state to the base configuration.
   * Useful for testing or manual intervention.
   */
  public void resetToBaseConfiguration() {
    final RateLimiterConfig baseConfig = baseConfigResolver.get();
    currentConfig.set(baseConfig);
    successfulRequests.set(0);
    failedRequests.set(0);
    rateLimitExceeded.set(0);
    lastAdaptationTime.set(clock.millis());
  }

  /**
   * Gets statistics about the adaptive behavior.
   */
  public AdaptiveStats getAdaptiveStats() {
    final RateLimiterConfig baseConfig = baseConfigResolver.get();
    final RateLimiterConfig current = currentConfig.get();
    return new AdaptiveStats(
        baseConfig.bucketSize(),
        current.bucketSize(),
        getCurrentAdaptationFactor(),
        Instant.ofEpochMilli(lastAdaptationTime.get())
    );
  }

  /**
   * Statistics about adaptive rate limiter behavior.
   */
  public record AdaptiveStats(
      int baseBucketSize,
      int currentBucketSize,
      double adaptationFactor,
      Instant lastAdaptationTime
  ) {}
}