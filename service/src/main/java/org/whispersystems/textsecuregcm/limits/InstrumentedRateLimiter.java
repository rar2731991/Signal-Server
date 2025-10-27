/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletionStage;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;

/**
 * A rate limiter wrapper that provides comprehensive instrumentation and metrics collection.
 * This wrapper delegates to an underlying rate limiter while collecting detailed metrics
 * about rate limiting behavior and performance.
 */
public class InstrumentedRateLimiter implements RateLimiter {

  private final RateLimiter delegate;
  private final RateLimitMetricsCollector metricsCollector;
  private final String limiterName;
  private final Clock clock;

  public InstrumentedRateLimiter(
      final String limiterName,
      final RateLimiter delegate,
      final RateLimitMetricsCollector metricsCollector,
      final Clock clock) {
    
    this.limiterName = requireNonNull(limiterName);
    this.delegate = requireNonNull(delegate);
    this.metricsCollector = requireNonNull(metricsCollector);
    this.clock = requireNonNull(clock);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final Instant start = clock.instant();
    
    try {
      delegate.validate(key, amount);
      
      // Record successful validation
      final Duration latency = Duration.between(start, clock.instant());
      metricsCollector.recordValidation(limiterName, key, amount, latency);
      
    } catch (final RateLimitExceededException e) {
      // Record rate limit violation
      final Duration latency = Duration.between(start, clock.instant());
      metricsCollector.recordExceeded(limiterName, key, amount, 
          e.getRetryDuration().orElse(Duration.ZERO));
      
      throw e;
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    final Instant start = clock.instant();
    
    return delegate.validateAsync(key, amount)
        .whenComplete((result, throwable) -> {
          final Duration latency = Duration.between(start, clock.instant());
          
          if (throwable == null) {
            // Successful validation
            metricsCollector.recordValidation(limiterName, key, amount, latency);
          } else {
            // Check if it's a rate limit exception
            Throwable cause = throwable;
            while (cause.getCause() != null) {
              cause = cause.getCause();
            }
            
            if (cause instanceof RateLimitExceededException rateLimitException) {
              metricsCollector.recordExceeded(limiterName, key, amount,
                  rateLimitException.getRetryDuration().orElse(Duration.ZERO));
            }
          }
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final Instant start = clock.instant();
    
    try {
      final boolean result = delegate.hasAvailablePermits(key, permits);
      
      // Record the check operation
      final Duration latency = Duration.between(start, clock.instant());
      metricsCollector.recordValidation(limiterName, key + "_check", permits, latency);
      
      return result;
    } catch (final Exception e) {
      // Record Redis operation failure if applicable
      final Duration latency = Duration.between(start, clock.instant());
      metricsCollector.recordRedisOperation(limiterName, "hasAvailablePermits", latency, false);
      throw e;
    }
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final Instant start = clock.instant();
    
    return delegate.hasAvailablePermitsAsync(key, amount)
        .whenComplete((result, throwable) -> {
          final Duration latency = Duration.between(start, clock.instant());
          
          if (throwable == null) {
            // Record successful check
            metricsCollector.recordValidation(limiterName, key + "_check_async", amount, latency);
          } else {
            // Record Redis operation failure
            metricsCollector.recordRedisOperation(limiterName, "hasAvailablePermitsAsync", latency, false);
          }
        });
  }

  @Override
  public void clear(final String key) {
    final Instant start = clock.instant();
    
    try {
      delegate.clear(key);
      
      // Record successful clear
      final Duration latency = Duration.between(start, clock.instant());
      metricsCollector.recordClear(limiterName, key);
      metricsCollector.recordRedisOperation(limiterName, "clear", latency, true);
      
    } catch (final Exception e) {
      // Record Redis operation failure
      final Duration latency = Duration.between(start, clock.instant());
      metricsCollector.recordRedisOperation(limiterName, "clear", latency, false);
      throw e;
    }
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    final Instant start = clock.instant();
    
    return delegate.clearAsync(key)
        .whenComplete((result, throwable) -> {
          final Duration latency = Duration.between(start, clock.instant());
          
          if (throwable == null) {
            // Record successful clear
            metricsCollector.recordClear(limiterName, key);
            metricsCollector.recordRedisOperation(limiterName, "clearAsync", latency, true);
          } else {
            // Record Redis operation failure
            metricsCollector.recordRedisOperation(limiterName, "clearAsync", latency, false);
          }
        });
  }

  @Override
  public RateLimiterConfig config() {
    return delegate.config();
  }

  /**
   * Gets the underlying delegate rate limiter.
   * 
   * @return the delegate rate limiter
   */
  public RateLimiter getDelegate() {
    return delegate;
  }

  /**
   * Gets the name of this rate limiter.
   * 
   * @return the limiter name
   */
  public String getLimiterName() {
    return limiterName;
  }
}