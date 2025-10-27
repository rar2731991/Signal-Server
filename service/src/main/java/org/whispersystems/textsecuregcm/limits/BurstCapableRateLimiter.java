/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.util.concurrent.CompletionStage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * A rate limiter that supports burst capacity in addition to regular rate limiting.
 * When regular rate limits are exceeded, this limiter will attempt to use burst tokens
 * to allow short-term spikes in activity.
 */
public class BurstCapableRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(BurstCapableRateLimiter.class);

  private final RateLimiter delegate;
  private final BurstCapacityManager burstCapacityManager;
  private final String name;

  // Metrics
  private final Counter burstTokensUsedCounter;
  private final Counter regularValidationsCounter;
  private final Counter burstValidationsCounter;

  public BurstCapableRateLimiter(
      final String name,
      final RateLimiter delegate,
      final BurstCapacityManager burstCapacityManager) {
    
    this.name = requireNonNull(name);
    this.delegate = requireNonNull(delegate);
    this.burstCapacityManager = requireNonNull(burstCapacityManager);

    // Initialize metrics
    this.burstTokensUsedCounter = Counter.builder(MetricsUtil.name(getClass(), "burstTokensUsed"))
        .description("Number of burst tokens used when regular rate limit exceeded")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.regularValidationsCounter = Counter.builder(MetricsUtil.name(getClass(), "regularValidations"))
        .description("Number of validations that passed regular rate limiting")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.burstValidationsCounter = Counter.builder(MetricsUtil.name(getClass(), "burstValidations"))
        .description("Number of validations that required burst tokens")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);

    logger.info("Created burst-capable rate limiter for: {}", name);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    try {
      // First try regular rate limiting
      delegate.validate(key, amount);
      regularValidationsCounter.increment();
    } catch (final RateLimitExceededException e) {
      // Regular rate limit exceeded, try burst tokens
      if (burstCapacityManager.tryConsumeBurstTokens(key, amount)) {
        burstValidationsCounter.increment();
        burstTokensUsedCounter.increment(amount);
        logger.debug("Used {} burst tokens for key: {}", amount, key);
      } else {
        // Both regular and burst limits exceeded
        logger.debug("Both regular and burst limits exceeded for key: {}, amount: {}", key, amount);
        throw e;
      }
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    return delegate.validateAsync(key, amount)
        .handle((result, throwable) -> {
          if (throwable == null) {
            regularValidationsCounter.increment();
            return result;
          }
          
          // Check if it's a rate limit exception
          final Throwable cause = throwable.getCause();
          if (cause instanceof RateLimitExceededException rateLimitException) {
            // Try burst tokens
            if (burstCapacityManager.tryConsumeBurstTokens(key, amount)) {
              burstValidationsCounter.increment();
              burstTokensUsedCounter.increment(amount);
              logger.debug("Used {} burst tokens for key: {}", amount, key);
              return result;
            }
          }
          
          // Re-throw the original exception
          if (throwable instanceof RuntimeException runtimeException) {
            throw runtimeException;
          } else {
            throw new RuntimeException(throwable);
          }
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    // Check both regular and burst capacity
    return delegate.hasAvailablePermits(key, permits) || 
           burstCapacityManager.hasAvailableBurstTokens(key, permits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    return delegate.hasAvailablePermitsAsync(key, amount)
        .thenApply(hasRegularPermits -> {
          if (hasRegularPermits) {
            return true;
          }
          // Check burst capacity if regular permits not available
          return burstCapacityManager.hasAvailableBurstTokens(key, amount);
        });
  }

  @Override
  public void clear(final String key) {
    delegate.clear(key);
    burstCapacityManager.clearBurstTokens(key);
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    burstCapacityManager.clearBurstTokens(key);
    return delegate.clearAsync(key);
  }

  @Override
  public RateLimiterConfig config() {
    return delegate.config();
  }

  /**
   * Gets the number of available burst tokens for a key.
   * 
   * @param key the rate limiting key
   * @return the number of available burst tokens
   */
  public int getAvailableBurstTokens(final String key) {
    return burstCapacityManager.getAvailableBurstTokens(key);
  }

  /**
   * Checks if burst tokens are available for a key.
   * 
   * @param key the rate limiting key
   * @param amount the number of tokens to check
   * @return true if burst tokens are available
   */
  public boolean hasBurstTokensAvailable(final String key, final int amount) {
    return burstCapacityManager.hasAvailableBurstTokens(key, amount);
  }
}