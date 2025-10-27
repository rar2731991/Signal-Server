/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;

/**
 * Hierarchical rate limiter that enforces multiple levels of rate limiting.
 * For example: per-user limits, per-IP limits, and global limits.
 * 
 * The rate limiter checks all levels in order and fails if any level is exceeded.
 * This allows for fine-grained control over different types of abuse patterns.
 */
public class HierarchicalRateLimiter implements RateLimiter {

  private final List<RateLimiterLevel> levels;
  private final RateLimitingMetrics.RateLimiterMetrics metrics;

  public HierarchicalRateLimiter(
      final List<RateLimiterLevel> levels,
      final RateLimitingMetrics rateLimitingMetrics) {
    this.levels = requireNonNull(levels);
    this.metrics = rateLimitingMetrics.forRateLimiter("hierarchical");
    
    if (levels.isEmpty()) {
      throw new IllegalArgumentException("At least one rate limiter level must be provided");
    }
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    metrics.recordValidationRequest(amount);
    
    RateLimitExceededException firstException = null;
    Duration shortestRetryAfter = Duration.ofDays(1);
    
    for (final RateLimiterLevel level : levels) {
      try {
        final String levelKey = level.keyExtractor().apply(key);
        level.rateLimiter().validate(levelKey, amount);
      } catch (final RateLimitExceededException e) {
        if (firstException == null) {
          firstException = e;
        }
        if (e.getRetryDuration().compareTo(shortestRetryAfter) < 0) {
          shortestRetryAfter = e.getRetryDuration();
        }
      }
    }
    
    if (firstException != null) {
      metrics.recordValidationFailure(amount, shortestRetryAfter);
      throw new RateLimitExceededException(shortestRetryAfter);
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    metrics.recordValidationRequest(amount);
    
    final List<CompletionStage<Void>> validations = levels.stream()
        .map(level -> {
          final String levelKey = level.keyExtractor().apply(key);
          return level.rateLimiter().validateAsync(levelKey, amount);
        })
        .toList();

    return CompletableFuture.allOf(validations.toArray(new CompletableFuture[0]))
        .exceptionally(throwable -> {
          // Find the shortest retry duration from all exceptions
          Duration shortestRetryAfter = Duration.ofDays(1);
          boolean hasRateLimitException = false;
          
          Throwable current = throwable;
          while (current != null) {
            if (current instanceof RateLimitExceededException rle) {
              hasRateLimitException = true;
              if (rle.getRetryDuration().compareTo(shortestRetryAfter) < 0) {
                shortestRetryAfter = rle.getRetryDuration();
              }
            }
            current = current.getCause();
          }
          
          if (hasRateLimitException) {
            metrics.recordValidationFailure(amount, shortestRetryAfter);
            throw ExceptionUtils.wrap(new RateLimitExceededException(shortestRetryAfter));
          }
          
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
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
    final List<CompletionStage<Boolean>> checks = levels.stream()
        .map(level -> {
          final String levelKey = level.keyExtractor().apply(key);
          return level.rateLimiter().hasAvailablePermitsAsync(levelKey, amount);
        })
        .toList();

    return CompletableFuture.allOf(checks.toArray(new CompletableFuture[0]))
        .thenApply(ignored -> checks.stream()
            .allMatch(stage -> stage.toCompletableFuture().join()));
  }

  @Override
  public void clear(final String key) {
    for (final RateLimiterLevel level : levels) {
      final String levelKey = level.keyExtractor().apply(key);
      level.rateLimiter().clear(levelKey);
    }
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    final List<CompletionStage<Void>> clears = levels.stream()
        .map(level -> {
          final String levelKey = level.keyExtractor().apply(key);
          return level.rateLimiter().clearAsync(levelKey);
        })
        .toList();

    return CompletableFuture.allOf(clears.toArray(new CompletableFuture[0]));
  }

  @Override
  public RateLimiterConfig config() {
    // Return the most restrictive configuration
    return levels.stream()
        .map(level -> level.rateLimiter().config())
        .reduce((config1, config2) -> {
          // Choose the more restrictive configuration
          final double rate1 = config1.leakRatePerMillis();
          final double rate2 = config2.leakRatePerMillis();
          return rate1 < rate2 ? config1 : config2;
        })
        .orElseThrow(() -> new IllegalStateException("No rate limiter levels configured"));
  }

  /**
   * Get the number of configured levels.
   */
  public int getLevelCount() {
    return levels.size();
  }

  /**
   * Get a specific level by index.
   */
  public RateLimiterLevel getLevel(int index) {
    return levels.get(index);
  }

  /**
   * Represents a single level in the hierarchical rate limiter.
   */
  public record RateLimiterLevel(
      String name,
      RateLimiter rateLimiter,
      KeyExtractor keyExtractor) {
  }

  /**
   * Function interface for extracting keys at different levels.
   */
  @FunctionalInterface
  public interface KeyExtractor extends java.util.function.Function<String, String> {
  }

  /**
   * Common key extractors for hierarchical rate limiting.
   */
  public static class KeyExtractors {
    
    /**
     * Extract user ID from a composite key (assumes format: "userId::other").
     */
    public static KeyExtractor userId() {
      return key -> {
        final String[] parts = key.split("::", 2);
        return parts.length > 0 ? parts[0] : key;
      };
    }

    /**
     * Extract IP address from a composite key (assumes format: "userId::ipAddress").
     */
    public static KeyExtractor ipAddress() {
      return key -> {
        final String[] parts = key.split("::", 2);
        return parts.length > 1 ? parts[1] : key;
      };
    }

    /**
     * Use the key as-is (identity function).
     */
    public static KeyExtractor identity() {
      return key -> key;
    }

    /**
     * Extract a constant key for global rate limiting.
     */
    public static KeyExtractor constant(final String constantKey) {
      return key -> constantKey;
    }

    /**
     * Extract UUID from key and return its string representation.
     */
    public static KeyExtractor uuid() {
      return key -> {
        try {
          return UUID.fromString(key).toString();
        } catch (IllegalArgumentException e) {
          return key;
        }
      };
    }

    /**
     * Extract the first N characters of the key (useful for prefix-based grouping).
     */
    public static KeyExtractor prefix(final int length) {
      return key -> key.length() > length ? key.substring(0, length) : key;
    }

    /**
     * Hash the key to distribute load (useful for sharding).
     */
    public static KeyExtractor hash(final int buckets) {
      return key -> String.valueOf(Math.abs(key.hashCode()) % buckets);
    }
  }
}