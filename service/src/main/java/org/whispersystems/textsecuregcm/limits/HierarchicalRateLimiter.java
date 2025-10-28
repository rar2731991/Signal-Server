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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;

/**
 * A hierarchical rate limiter that enforces multiple levels of rate limiting
 * with different priorities. Checks are performed in order of priority, and
 * the most restrictive limit is enforced.
 * 
 * Typical hierarchy:
 * 1. Account-level limits (most specific)
 * 2. IP-level limits (medium specificity)
 * 3. Global limits (least specific, system-wide protection)
 */
public class HierarchicalRateLimiter implements RateLimiter {

  private final String name;
  private final List<RateLimiterLevel> levels;
  private final Counter levelViolationCounter;
  private final Counter totalRequestCounter;

  public HierarchicalRateLimiter(final String name, final List<RateLimiterLevel> levels) {
    this.name = requireNonNull(name);
    this.levels = requireNonNull(levels);
    
    if (levels.isEmpty()) {
      throw new IllegalArgumentException("At least one rate limiter level must be provided");
    }

    this.levelViolationCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "levelViolations"), "rateLimiterName", name);
    this.totalRequestCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "requests"), "rateLimiterName", name);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    totalRequestCounter.increment();
    
    RateLimitExceededException mostRestrictiveException = null;
    Duration shortestRetryAfter = null;

    for (final RateLimiterLevel level : levels) {
      try {
        final String levelKey = level.keyExtractor().apply(key);
        level.rateLimiter().validate(levelKey, amount);
      } catch (final RateLimitExceededException e) {
        Metrics.counter(levelViolationCounter.getId().getName(),
            "level", level.name(),
            "priority", String.valueOf(level.priority())
        ).increment();
        
        // Keep track of the most restrictive (shortest retry time) violation
        if (mostRestrictiveException == null || 
            (e.getRetryDuration().isPresent() && shortestRetryAfter != null &&
             e.getRetryDuration().get().compareTo(shortestRetryAfter) < 0)) {
          mostRestrictiveException = e;
          shortestRetryAfter = e.getRetryDuration().orElse(null);
        }
      }
    }

    if (mostRestrictiveException != null) {
      throw mostRestrictiveException;
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    totalRequestCounter.increment();
    
    // Create futures for all level validations
    final List<CompletableFuture<LevelResult>> levelFutures = levels.stream()
        .map(level -> {
          final String levelKey = level.keyExtractor().apply(key);
          return level.rateLimiter().validateAsync(levelKey, amount)
              .handle((result, throwable) -> new LevelResult(level, throwable))
              .toCompletableFuture();
        })
        .toList();

    // Wait for all validations to complete
    return CompletableFuture.allOf(levelFutures.toArray(new CompletableFuture[0]))
        .thenCompose(ignored -> {
          RateLimitExceededException mostRestrictiveException = null;
          Duration shortestRetryAfter = null;

          for (final CompletableFuture<LevelResult> future : levelFutures) {
            final LevelResult result = future.join();
            if (result.throwable() != null) {
              final Throwable unwrapped = ExceptionUtils.unwrap(result.throwable());
              if (unwrapped instanceof RateLimitExceededException rateLimitException) {
                Metrics.counter(levelViolationCounter.getId().getName(),
                    "level", result.level().name(),
                    "priority", String.valueOf(result.level().priority())
                ).increment();
                
                // Keep track of the most restrictive violation
                if (mostRestrictiveException == null || 
                    (rateLimitException.getRetryDuration().isPresent() && shortestRetryAfter != null &&
                     rateLimitException.getRetryDuration().get().compareTo(shortestRetryAfter) < 0)) {
                  mostRestrictiveException = rateLimitException;
                  shortestRetryAfter = rateLimitException.getRetryDuration().orElse(null);
                }
              }
            }
          }

          if (mostRestrictiveException != null) {
            return CompletableFuture.<Void>failedFuture(mostRestrictiveException);
          }
          
          return CompletableFuture.completedFuture((Void) null);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    // All levels must have available permits
    for (final RateLimiterLevel level : levels) {
      final String levelKey = level.keyExtractor().apply(key);
      if (!level.rateLimiter().hasAvailablePermits(levelKey, permits)) {
        return false;
      }
    }
    return true;
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    // Create futures for all level checks
    final List<CompletableFuture<Boolean>> levelFutures = levels.stream()
        .map(level -> {
          final String levelKey = level.keyExtractor().apply(key);
          return level.rateLimiter().hasAvailablePermitsAsync(levelKey, amount)
              .toCompletableFuture();
        })
        .toList();

    // Wait for all checks to complete
    return CompletableFuture.allOf(levelFutures.toArray(new CompletableFuture[0]))
        .thenApply(ignored -> {
          // All levels must have available permits
          return levelFutures.stream()
              .allMatch(CompletableFuture::join);
        });
  }

  @Override
  public void clear(final String key) {
    // Clear all levels
    for (final RateLimiterLevel level : levels) {
      final String levelKey = level.keyExtractor().apply(key);
      level.rateLimiter().clear(levelKey);
    }
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    // Create futures for all level clears
    final List<CompletableFuture<Void>> clearFutures = levels.stream()
        .map(level -> {
          final String levelKey = level.keyExtractor().apply(key);
          return level.rateLimiter().clearAsync(levelKey).toCompletableFuture();
        })
        .toList();

    // Wait for all clears to complete
    return CompletableFuture.allOf(clearFutures.toArray(new CompletableFuture[0]));
  }

  @Override
  public RateLimiterConfig config() {
    // Return the configuration of the first (highest priority) level
    return levels.get(0).rateLimiter().config();
  }

  /**
   * Gets the configuration for a specific level.
   */
  public RateLimiterConfig getConfigForLevel(final String levelName) {
    return levels.stream()
        .filter(level -> level.name().equals(levelName))
        .findFirst()
        .map(level -> level.rateLimiter().config())
        .orElseThrow(() -> new IllegalArgumentException("Level not found: " + levelName));
  }

  /**
   * Gets all configured levels.
   */
  public List<RateLimiterLevel> getLevels() {
    return List.copyOf(levels);
  }

  /**
   * Represents a single level in the hierarchical rate limiter.
   */
  public record RateLimiterLevel(
      String name,
      int priority,
      RateLimiter rateLimiter,
      Function<String, String> keyExtractor
  ) {
    public RateLimiterLevel {
      requireNonNull(name);
      requireNonNull(rateLimiter);
      requireNonNull(keyExtractor);
    }
  }

  /**
   * Result of a level validation for async operations.
   */
  private record LevelResult(RateLimiterLevel level, Throwable throwable) {}

  /**
   * Builder for creating hierarchical rate limiters.
   */
  public static class Builder {
    private final String name;
    private final List<RateLimiterLevel> levels = new java.util.ArrayList<>();

    public Builder(final String name) {
      this.name = requireNonNull(name);
    }

    /**
     * Adds a rate limiting level with the specified priority.
     * Lower priority numbers are checked first.
     */
    public Builder addLevel(final String levelName, final int priority, 
                           final RateLimiter rateLimiter, 
                           final Function<String, String> keyExtractor) {
      levels.add(new RateLimiterLevel(levelName, priority, rateLimiter, keyExtractor));
      return this;
    }

    /**
     * Adds an account-level rate limiter (priority 1).
     */
    public Builder addAccountLevel(final RateLimiter rateLimiter) {
      return addLevel("account", 1, rateLimiter, key -> "account:" + key);
    }

    /**
     * Adds an IP-level rate limiter (priority 2).
     */
    public Builder addIpLevel(final RateLimiter rateLimiter, final Function<String, String> ipExtractor) {
      return addLevel("ip", 2, rateLimiter, key -> "ip:" + ipExtractor.apply(key));
    }

    /**
     * Adds a global rate limiter (priority 3).
     */
    public Builder addGlobalLevel(final RateLimiter rateLimiter) {
      return addLevel("global", 3, rateLimiter, key -> "global");
    }

    public HierarchicalRateLimiter build() {
      // Sort levels by priority
      levels.sort((a, b) -> Integer.compare(a.priority(), b.priority()));
      return new HierarchicalRateLimiter(name, levels);
    }
  }
}