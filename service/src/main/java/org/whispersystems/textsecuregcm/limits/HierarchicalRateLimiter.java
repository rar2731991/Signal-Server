/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;

/**
 * Hierarchical rate limiter that applies multiple rate limits in sequence.
 * Useful for implementing user + IP + global rate limiting scenarios.
 */
public class HierarchicalRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<EnhancedRateLimiterConfig> configResolver;
  private final List<RateLimiter> rateLimiters;
  private final List<String> limiterNames;
  
  // Metrics
  private final Counter limitExceededCounter;
  private final Counter requestCounter;

  public HierarchicalRateLimiter(
      final String name,
      final Supplier<EnhancedRateLimiterConfig> configResolver,
      final List<RateLimiter> rateLimiters,
      final List<String> limiterNames) {
    this.name = requireNonNull(name);
    this.configResolver = requireNonNull(configResolver);
    this.rateLimiters = requireNonNull(rateLimiters);
    this.limiterNames = requireNonNull(limiterNames);
    
    if (rateLimiters.size() != limiterNames.size()) {
      throw new IllegalArgumentException("Rate limiters and names lists must have the same size");
    }
    
    this.limitExceededCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "exceeded"), 
        "rateLimiterName", name,
        "algorithm", "hierarchical"
    );
    this.requestCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "requests"),
        "rateLimiterName", name,
        "algorithm", "hierarchical"
    );
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    requestCounter.increment();
    
    // Apply all rate limiters in sequence
    // If any fails, we need to "rollback" the successful ones
    int appliedCount = 0;
    try {
      for (int i = 0; i < rateLimiters.size(); i++) {
        final RateLimiter limiter = rateLimiters.get(i);
        final String limiterKey = buildHierarchicalKey(key, limiterNames.get(i));
        limiter.validate(limiterKey, amount);
        appliedCount++;
      }
    } catch (RateLimitExceededException e) {
      limitExceededCounter.increment();
      // Rollback successful validations by clearing them
      // This is a best-effort rollback - in high concurrency scenarios,
      // some permits might be "lost" but this prevents unfair advantage
      rollbackValidations(key, amount, appliedCount);
      throw e;
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    requestCounter.increment();
    
    return validateHierarchicallyAsync(key, amount, 0)
        .exceptionally(throwable -> {
          if (ExceptionUtils.unwrap(throwable) instanceof RateLimitExceededException) {
            limitExceededCounter.increment();
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    // Check all rate limiters - all must have available permits
    for (int i = 0; i < rateLimiters.size(); i++) {
      final RateLimiter limiter = rateLimiters.get(i);
      final String limiterKey = buildHierarchicalKey(key, limiterNames.get(i));
      if (!limiter.hasAvailablePermits(limiterKey, permits)) {
        return false;
      }
    }
    return true;
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    return checkAvailablePermitsAsync(key, amount, 0);
  }

  @Override
  public void clear(final String key) {
    // Clear all hierarchical rate limiters
    for (int i = 0; i < rateLimiters.size(); i++) {
      final RateLimiter limiter = rateLimiters.get(i);
      final String limiterKey = buildHierarchicalKey(key, limiterNames.get(i));
      limiter.clear(limiterKey);
    }
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    final List<CompletionStage<Void>> clearFutures = rateLimiters.stream()
        .map(limiter -> {
          final int index = rateLimiters.indexOf(limiter);
          final String limiterKey = buildHierarchicalKey(key, limiterNames.get(index));
          return limiter.clearAsync(limiterKey);
        })
        .toList();
    
    return CompletableFuture.allOf(clearFutures.toArray(new CompletableFuture[0]));
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get().toLegacyConfig();
  }

  public EnhancedRateLimiterConfig enhancedConfig() {
    return configResolver.get();
  }

  /**
   * Get the individual rate limiters in this hierarchy.
   */
  public List<RateLimiter> getRateLimiters() {
    return List.copyOf(rateLimiters);
  }

  /**
   * Get the names of the individual rate limiters.
   */
  public List<String> getLimiterNames() {
    return List.copyOf(limiterNames);
  }

  private CompletionStage<Void> validateHierarchicallyAsync(final String key, final int amount, final int index) {
    if (index >= rateLimiters.size()) {
      return CompletableFuture.completedFuture(null);
    }
    
    final RateLimiter limiter = rateLimiters.get(index);
    final String limiterKey = buildHierarchicalKey(key, limiterNames.get(index));
    
    return limiter.validateAsync(limiterKey, amount)
        .thenCompose(ignored -> validateHierarchicallyAsync(key, amount, index + 1))
        .exceptionally(throwable -> {
          // Rollback previous validations
          rollbackValidationsAsync(key, amount, index);
          throw ExceptionUtils.wrap(throwable);
        });
  }

  private CompletionStage<Boolean> checkAvailablePermitsAsync(final String key, final int amount, final int index) {
    if (index >= rateLimiters.size()) {
      return CompletableFuture.completedFuture(true);
    }
    
    final RateLimiter limiter = rateLimiters.get(index);
    final String limiterKey = buildHierarchicalKey(key, limiterNames.get(index));
    
    return limiter.hasAvailablePermitsAsync(limiterKey, amount)
        .thenCompose(hasPermits -> {
          if (!hasPermits) {
            return CompletableFuture.completedFuture(false);
          }
          return checkAvailablePermitsAsync(key, amount, index + 1);
        });
  }

  private void rollbackValidations(final String key, final int amount, final int appliedCount) {
    // Best effort rollback - clear the rate limiters that were successfully validated
    for (int i = 0; i < appliedCount; i++) {
      try {
        final RateLimiter limiter = rateLimiters.get(i);
        final String limiterKey = buildHierarchicalKey(key, limiterNames.get(i));
        // Note: This is a simplified rollback. In a production system,
        // you might want to implement more sophisticated rollback logic
        // that actually returns the consumed permits rather than clearing
        limiter.clear(limiterKey);
      } catch (Exception e) {
        // Log but don't fail the rollback
        System.err.println("Failed to rollback rate limiter " + limiterNames.get(i) + ": " + e.getMessage());
      }
    }
  }

  private void rollbackValidationsAsync(final String key, final int amount, final int appliedCount) {
    // Async rollback - fire and forget
    for (int i = 0; i < appliedCount; i++) {
      final RateLimiter limiter = rateLimiters.get(i);
      final String limiterKey = buildHierarchicalKey(key, limiterNames.get(i));
      limiter.clearAsync(limiterKey)
          .exceptionally(throwable -> {
            System.err.println("Failed to rollback rate limiter " + limiterNames.get(i) + ": " + throwable.getMessage());
            return null;
          });
    }
  }

  private String buildHierarchicalKey(final String baseKey, final String limiterName) {
    return limiterName + "::" + baseKey;
  }
}