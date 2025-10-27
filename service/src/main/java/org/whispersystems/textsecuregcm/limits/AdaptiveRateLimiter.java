/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * An adaptive rate limiter that dynamically adjusts rate limits based on system load and performance metrics.
 * This implementation monitors system health indicators and automatically scales rate limits up or down
 * to maintain optimal system performance while preventing abuse.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(AdaptiveRateLimiter.class);

  private final RateLimiter delegate;
  private final SystemLoadMonitor systemLoadMonitor;
  private final AtomicReference<Double> adaptiveMultiplier;
  private final String name;
  private final Clock clock;

  // Configuration parameters for adaptive behavior
  private static final double MIN_MULTIPLIER = 0.1; // Minimum 10% of original rate
  private static final double MAX_MULTIPLIER = 2.0; // Maximum 200% of original rate
  private static final double HIGH_LOAD_THRESHOLD = 0.8; // 80% system load
  private static final double LOW_LOAD_THRESHOLD = 0.3; // 30% system load
  private static final double ADJUSTMENT_FACTOR = 0.1; // 10% adjustment per evaluation

  public AdaptiveRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock,
      final SystemLoadMonitor systemLoadMonitor) {
    
    this.name = requireNonNull(name);
    this.clock = requireNonNull(clock);
    this.systemLoadMonitor = requireNonNull(systemLoadMonitor);
    this.adaptiveMultiplier = new AtomicReference<>(1.0);
    
    // Create adaptive config resolver that applies the multiplier
    final Supplier<RateLimiterConfig> adaptiveConfigResolver = () -> {
      final RateLimiterConfig baseConfig = configResolver.get();
      final double multiplier = adaptiveMultiplier.get();
      
      // Apply multiplier to bucket size (more/fewer tokens available)
      final int adaptiveBucketSize = Math.max(1, (int) (baseConfig.bucketSize() * multiplier));
      
      return new RateLimiterConfig(
          adaptiveBucketSize,
          baseConfig.permitRegenerationDuration(),
          baseConfig.failOpen()
      );
    };
    
    this.delegate = new DynamicRateLimiter(
        name + "_adaptive",
        adaptiveConfigResolver,
        validateScript,
        cluster,
        retryExecutor,
        clock
    );
    
    // Register metrics
    Gauge.builder(MetricsUtil.name(getClass(), "multiplier"))
        .description("Current adaptive multiplier for rate limiter")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry, this, AdaptiveRateLimiter::getCurrentMultiplier);
    
    logger.info("Created adaptive rate limiter for: {}", name);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    updateAdaptiveMultiplier();
    delegate.validate(key, amount);
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    updateAdaptiveMultiplier();
    return delegate.validateAsync(key, amount);
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    updateAdaptiveMultiplier();
    return delegate.hasAvailablePermits(key, permits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    updateAdaptiveMultiplier();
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
    return delegate.config();
  }

  /**
   * Gets the current adaptive multiplier being applied to the base rate limit configuration.
   * 
   * @return the current multiplier (1.0 = no adjustment, &lt;1.0 = more restrictive, &gt;1.0 = more permissive)
   */
  public double getCurrentMultiplier() {
    return adaptiveMultiplier.get();
  }

  /**
   * Updates the adaptive multiplier based on current system load.
   * This method is called before each rate limit validation to ensure
   * the most current system state is considered.
   */
  private void updateAdaptiveMultiplier() {
    try {
      final double currentLoad = systemLoadMonitor.getCurrentLoad();
      final double currentMultiplier = adaptiveMultiplier.get();
      double newMultiplier = currentMultiplier;

      if (currentLoad > HIGH_LOAD_THRESHOLD) {
        // High load: make rate limiting more restrictive
        newMultiplier = Math.max(MIN_MULTIPLIER, currentMultiplier - ADJUSTMENT_FACTOR);
        if (newMultiplier != currentMultiplier) {
          logger.debug("High system load detected ({}), reducing rate limit multiplier from {} to {}", 
              currentLoad, currentMultiplier, newMultiplier);
        }
      } else if (currentLoad < LOW_LOAD_THRESHOLD) {
        // Low load: make rate limiting more permissive
        newMultiplier = Math.min(MAX_MULTIPLIER, currentMultiplier + ADJUSTMENT_FACTOR);
        if (newMultiplier != currentMultiplier) {
          logger.debug("Low system load detected ({}), increasing rate limit multiplier from {} to {}", 
              currentLoad, currentMultiplier, newMultiplier);
        }
      }

      if (newMultiplier != currentMultiplier) {
        adaptiveMultiplier.set(newMultiplier);
      }
    } catch (final Exception e) {
      logger.warn("Failed to update adaptive multiplier for rate limiter: {}", name, e);
      // On error, maintain current multiplier to avoid disruption
    }
  }

  /**
   * Interface for monitoring system load to drive adaptive rate limiting decisions.
   */
  public interface SystemLoadMonitor {
    /**
     * Gets the current system load as a value between 0.0 and 1.0.
     * 
     * @return system load (0.0 = no load, 1.0 = maximum load)
     */
    double getCurrentLoad();
  }
}