/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * An adaptive rate limiter that adjusts its limits based on system load and performance metrics.
 * This limiter wraps another rate limiter and dynamically adjusts its configuration based on
 * system conditions such as CPU usage, memory pressure, and response times.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(AdaptiveRateLimiter.class);

  private final String name;
  private final RateLimiter delegateRateLimiter;
  private final SystemLoadMonitor systemLoadMonitor;
  private final AdaptiveRateLimiterConfig baseConfig;
  private final AtomicReference<RateLimiterConfig> currentConfig;
  private final Counter adaptationCounter;
  private final Gauge currentMultiplierGauge;
  private final Clock clock;

  private volatile double currentMultiplier = 1.0;
  private volatile long lastAdaptationTime = 0;

  public AdaptiveRateLimiter(
      final String name,
      final RateLimiter delegateRateLimiter,
      final SystemLoadMonitor systemLoadMonitor,
      final AdaptiveRateLimiterConfig baseConfig,
      final ScheduledExecutorService scheduler,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.delegateRateLimiter = requireNonNull(delegateRateLimiter);
    this.systemLoadMonitor = requireNonNull(systemLoadMonitor);
    this.baseConfig = requireNonNull(baseConfig);
    this.currentConfig = new AtomicReference<>(baseConfig.baseConfig());
    this.clock = requireNonNull(clock);
    this.lastAdaptationTime = clock.millis();

    this.adaptationCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "adaptations"), "rateLimiterName", name);
    this.currentMultiplierGauge = Gauge.builder(
        MetricsUtil.name(getClass(), "currentMultiplier"))
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry, this, AdaptiveRateLimiter::getCurrentMultiplier);

    // Schedule periodic adaptation
    scheduler.scheduleAtFixedRate(
        this::adaptRateLimit,
        baseConfig.adaptationInterval().toSeconds(),
        baseConfig.adaptationInterval().toSeconds(),
        TimeUnit.SECONDS
    );
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    delegateRateLimiter.validate(key, amount);
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    return delegateRateLimiter.validateAsync(key, amount);
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    return delegateRateLimiter.hasAvailablePermits(key, permits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    return delegateRateLimiter.hasAvailablePermitsAsync(key, amount);
  }

  @Override
  public void clear(final String key) {
    delegateRateLimiter.clear(key);
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return delegateRateLimiter.clearAsync(key);
  }

  @Override
  public RateLimiterConfig config() {
    return currentConfig.get();
  }

  public double getCurrentMultiplier() {
    return currentMultiplier;
  }

  private void adaptRateLimit() {
    try {
      final long currentTime = clock.millis();
      if (currentTime - lastAdaptationTime < baseConfig.adaptationInterval().toMillis()) {
        return; // Too soon to adapt again
      }

      final SystemLoadMetrics loadMetrics = systemLoadMonitor.getCurrentMetrics();
      final double newMultiplier = calculateAdaptationMultiplier(loadMetrics);

      if (Math.abs(newMultiplier - currentMultiplier) > baseConfig.minMultiplierChange()) {
        currentMultiplier = newMultiplier;
        updateRateLimiterConfig(newMultiplier);
        adaptationCounter.increment();
        lastAdaptationTime = currentTime;

        logger.debug("Adapted rate limiter '{}' with multiplier: {}, load metrics: {}",
            name, newMultiplier, loadMetrics);
      }
    } catch (Exception e) {
      logger.warn("Failed to adapt rate limiter '{}'", name, e);
    }
  }

  private double calculateAdaptationMultiplier(final SystemLoadMetrics loadMetrics) {
    double multiplier = 1.0;

    // Adjust based on CPU usage
    if (loadMetrics.cpuUsage() > baseConfig.highCpuThreshold()) {
      multiplier *= baseConfig.highLoadMultiplier();
    } else if (loadMetrics.cpuUsage() < baseConfig.lowCpuThreshold()) {
      multiplier *= baseConfig.lowLoadMultiplier();
    }

    // Adjust based on memory usage
    if (loadMetrics.memoryUsage() > baseConfig.highMemoryThreshold()) {
      multiplier *= baseConfig.highLoadMultiplier();
    }

    // Adjust based on response time
    if (loadMetrics.averageResponseTime().compareTo(baseConfig.highResponseTimeThreshold()) > 0) {
      multiplier *= baseConfig.highLoadMultiplier();
    } else if (loadMetrics.averageResponseTime().compareTo(baseConfig.lowResponseTimeThreshold()) < 0) {
      multiplier *= baseConfig.lowLoadMultiplier();
    }

    // Ensure multiplier stays within bounds
    return Math.max(baseConfig.minMultiplier(), 
                   Math.min(baseConfig.maxMultiplier(), multiplier));
  }

  private void updateRateLimiterConfig(final double multiplier) {
    final RateLimiterConfig baseRateConfig = baseConfig.baseConfig();
    final int adjustedBucketSize = (int) Math.max(1, baseRateConfig.bucketSize() * multiplier);
    
    final RateLimiterConfig newConfig = new RateLimiterConfig(
        adjustedBucketSize,
        baseRateConfig.permitRegenerationDuration(),
        baseRateConfig.failOpen()
    );
    
    currentConfig.set(newConfig);
  }
}