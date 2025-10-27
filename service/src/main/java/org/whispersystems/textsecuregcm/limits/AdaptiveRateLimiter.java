/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * Adaptive rate limiter that adjusts its limits based on system load and performance metrics.
 * 
 * This rate limiter monitors system health indicators and automatically adjusts
 * rate limits to maintain system stability while maximizing throughput.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private final String name;
  private final RateLimiter baseRateLimiter;
  private final SystemLoadMonitor systemLoadMonitor;
  private final AdaptiveRateLimiterConfig config;
  private final RateLimitingMetrics.RateLimiterMetrics metrics;
  
  private final AtomicReference<AdaptationState> currentState;

  public AdaptiveRateLimiter(
      final String name,
      final RateLimiter baseRateLimiter,
      final SystemLoadMonitor systemLoadMonitor,
      final AdaptiveRateLimiterConfig config,
      final RateLimitingMetrics rateLimitingMetrics) {
    this.name = requireNonNull(name);
    this.baseRateLimiter = requireNonNull(baseRateLimiter);
    this.systemLoadMonitor = requireNonNull(systemLoadMonitor);
    this.config = requireNonNull(config);
    this.metrics = rateLimitingMetrics.forRateLimiter("adaptive_" + name);
    
    this.currentState = new AtomicReference<>(new AdaptationState(
        1.0, // Start with no adjustment
        Instant.now(),
        SystemLoadLevel.NORMAL
    ));

    // Register gauge for current adaptation factor
    Gauge.builder(MetricsUtil.name(AdaptiveRateLimiter.class, "adaptation", "factor"))
        .tag("rateLimiter", name)
        .description("Current adaptation factor applied to rate limits")
        .register(Metrics.globalRegistry, this, limiter -> limiter.currentState.get().adaptationFactor());
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final AdaptationState state = updateAdaptationState();
    final int adjustedAmount = calculateAdjustedAmount(amount, state.adaptationFactor());
    
    metrics.recordValidationRequest(amount);
    
    try {
      baseRateLimiter.validate(key, adjustedAmount);
    } catch (final RateLimitExceededException e) {
      // Adjust retry duration based on current system load
      final Duration adjustedRetryAfter = adjustRetryDuration(e.getRetryDuration(), state);
      metrics.recordValidationFailure(amount, adjustedRetryAfter);
      throw new RateLimitExceededException(adjustedRetryAfter);
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    final AdaptationState state = updateAdaptationState();
    final int adjustedAmount = calculateAdjustedAmount(amount, state.adaptationFactor());
    
    metrics.recordValidationRequest(amount);
    
    return baseRateLimiter.validateAsync(key, adjustedAmount)
        .exceptionally(throwable -> {
          if (throwable instanceof RateLimitExceededException rle) {
            final Duration adjustedRetryAfter = adjustRetryDuration(rle.getRetryDuration(), state);
            metrics.recordValidationFailure(amount, adjustedRetryAfter);
            throw new RateLimitExceededException(adjustedRetryAfter);
          }
          throw new RuntimeException(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final AdaptationState state = updateAdaptationState();
    final int adjustedPermits = calculateAdjustedAmount(permits, state.adaptationFactor());
    return baseRateLimiter.hasAvailablePermits(key, adjustedPermits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final AdaptationState state = updateAdaptationState();
    final int adjustedAmount = calculateAdjustedAmount(amount, state.adaptationFactor());
    return baseRateLimiter.hasAvailablePermitsAsync(key, adjustedAmount);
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

  /**
   * Get the current adaptation factor.
   */
  public double getCurrentAdaptationFactor() {
    return currentState.get().adaptationFactor();
  }

  /**
   * Get the current system load level.
   */
  public SystemLoadLevel getCurrentLoadLevel() {
    return currentState.get().loadLevel();
  }

  private AdaptationState updateAdaptationState() {
    final Instant now = Instant.now();
    final AdaptationState current = currentState.get();
    
    // Only update if enough time has passed since last update
    if (Duration.between(current.lastUpdate(), now).compareTo(config.adaptationInterval()) < 0) {
      return current;
    }

    final SystemLoadLevel currentLoad = systemLoadMonitor.getCurrentLoadLevel();
    final double newAdaptationFactor = calculateAdaptationFactor(currentLoad, current);
    
    final AdaptationState newState = new AdaptationState(
        newAdaptationFactor,
        now,
        currentLoad
    );
    
    currentState.compareAndSet(current, newState);
    return newState;
  }

  private double calculateAdaptationFactor(final SystemLoadLevel loadLevel, final AdaptationState currentState) {
    final double currentFactor = currentState.adaptationFactor();
    
    return switch (loadLevel) {
      case LOW -> Math.min(config.maxAdaptationFactor(), 
          currentFactor * config.adaptationStepSize());
      case NORMAL -> smoothTransition(currentFactor, 1.0, config.adaptationStepSize());
      case HIGH -> Math.max(config.minAdaptationFactor(), 
          currentFactor / config.adaptationStepSize());
      case CRITICAL -> config.minAdaptationFactor();
    };
  }

  private double smoothTransition(final double current, final double target, final double stepSize) {
    if (Math.abs(current - target) < 0.01) {
      return target;
    }
    
    if (current > target) {
      return Math.max(target, current / stepSize);
    } else {
      return Math.min(target, current * stepSize);
    }
  }

  private int calculateAdjustedAmount(final int originalAmount, final double adaptationFactor) {
    // When adaptation factor is < 1.0, we're being more restrictive
    // When adaptation factor is > 1.0, we're being more permissive
    return Math.max(1, (int) Math.ceil(originalAmount / adaptationFactor));
  }

  private Duration adjustRetryDuration(final Duration originalDuration, final AdaptationState state) {
    // Adjust retry duration based on system load
    return switch (state.loadLevel()) {
      case LOW -> originalDuration.dividedBy(2); // Shorter retry for low load
      case NORMAL -> originalDuration;
      case HIGH -> originalDuration.multipliedBy(2); // Longer retry for high load
      case CRITICAL -> originalDuration.multipliedBy(4); // Much longer retry for critical load
    };
  }

  /**
   * Represents the current adaptation state.
   */
  private record AdaptationState(
      double adaptationFactor,
      Instant lastUpdate,
      SystemLoadLevel loadLevel) {
  }

  /**
   * Configuration for adaptive rate limiting.
   */
  public record AdaptiveRateLimiterConfig(
      Duration adaptationInterval,
      double adaptationStepSize,
      double minAdaptationFactor,
      double maxAdaptationFactor) {

    public AdaptiveRateLimiterConfig {
      if (adaptationInterval.isNegative() || adaptationInterval.isZero()) {
        throw new IllegalArgumentException("Adaptation interval must be positive");
      }
      if (adaptationStepSize <= 1.0) {
        throw new IllegalArgumentException("Adaptation step size must be greater than 1.0");
      }
      if (minAdaptationFactor <= 0 || minAdaptationFactor > 1.0) {
        throw new IllegalArgumentException("Min adaptation factor must be between 0 and 1");
      }
      if (maxAdaptationFactor < 1.0) {
        throw new IllegalArgumentException("Max adaptation factor must be at least 1.0");
      }
      if (minAdaptationFactor >= maxAdaptationFactor) {
        throw new IllegalArgumentException("Min adaptation factor must be less than max");
      }
    }

    public static AdaptiveRateLimiterConfig defaultConfig() {
      return new AdaptiveRateLimiterConfig(
          Duration.ofSeconds(30), // Update every 30 seconds
          1.2, // 20% adjustment steps
          0.1, // Can reduce to 10% of original rate
          2.0  // Can increase to 200% of original rate
      );
    }
  }

  /**
   * System load levels for adaptive rate limiting.
   */
  public enum SystemLoadLevel {
    LOW,     // System is under low load, can be more permissive
    NORMAL,  // System is under normal load, use standard rates
    HIGH,    // System is under high load, be more restrictive
    CRITICAL // System is under critical load, be very restrictive
  }

  /**
   * Interface for monitoring system load.
   */
  public interface SystemLoadMonitor {
    SystemLoadLevel getCurrentLoadLevel();
  }

  /**
   * Default system load monitor based on JVM metrics.
   */
  public static class JvmSystemLoadMonitor implements SystemLoadMonitor {
    
    private final double highLoadThreshold;
    private final double criticalLoadThreshold;
    private final long highMemoryThreshold;
    private final long criticalMemoryThreshold;

    public JvmSystemLoadMonitor() {
      this(0.7, 0.9, 0.8, 0.95);
    }

    public JvmSystemLoadMonitor(
        final double highLoadThreshold,
        final double criticalLoadThreshold,
        final double highMemoryThreshold,
        final double criticalMemoryThreshold) {
      this.highLoadThreshold = highLoadThreshold;
      this.criticalLoadThreshold = criticalLoadThreshold;
      this.highMemoryThreshold = (long) (Runtime.getRuntime().maxMemory() * highMemoryThreshold);
      this.criticalMemoryThreshold = (long) (Runtime.getRuntime().maxMemory() * criticalMemoryThreshold);
    }

    @Override
    public SystemLoadLevel getCurrentLoadLevel() {
      final Runtime runtime = Runtime.getRuntime();
      final long usedMemory = runtime.totalMemory() - runtime.freeMemory();
      final double memoryUsageRatio = (double) usedMemory / runtime.maxMemory();
      
      // Get system CPU load (Java 14+)
      final double cpuLoad = getCpuLoad();
      
      if (cpuLoad >= criticalLoadThreshold || usedMemory >= criticalMemoryThreshold) {
        return SystemLoadLevel.CRITICAL;
      } else if (cpuLoad >= highLoadThreshold || usedMemory >= highMemoryThreshold) {
        return SystemLoadLevel.HIGH;
      } else if (cpuLoad < 0.3 && memoryUsageRatio < 0.5) {
        return SystemLoadLevel.LOW;
      } else {
        return SystemLoadLevel.NORMAL;
      }
    }

    private double getCpuLoad() {
      try {
        final var osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOsBean) {
          return sunOsBean.getCpuLoad();
        }
      } catch (Exception e) {
        // Fallback to process CPU load or return moderate load
      }
      return 0.5; // Default to normal load if we can't measure
    }
  }
}