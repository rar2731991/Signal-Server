/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;

/**
 * A rate limiter wrapper that adjusts limits based on user behavior analysis.
 * Users with suspicious behavior patterns get stricter limits.
 */
public class BehaviorAwareRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(BehaviorAwareRateLimiter.class);

  private final String name;
  private final RateLimiter delegateRateLimiter;
  private final BehaviorAnalyzer behaviorAnalyzer;
  private final Clock clock;

  public BehaviorAwareRateLimiter(
      final String name,
      final RateLimiter delegateRateLimiter,
      final BehaviorAnalyzer behaviorAnalyzer,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.delegateRateLimiter = requireNonNull(delegateRateLimiter);
    this.behaviorAnalyzer = requireNonNull(behaviorAnalyzer);
    this.clock = requireNonNull(clock);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    try {
      validateAsync(key, amount).toCompletableFuture().join();
    } catch (Exception e) {
      final Throwable cause = ExceptionUtils.unwrap(e);
      if (cause instanceof RateLimitExceededException rateLimitException) {
        throw rateLimitException;
      }
      throw new RuntimeException("Unexpected error during rate limit validation", cause);
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    final String identifier = extractIdentifier(key);
    final String ipAddress = extractIpAddress(key);
    
    if (identifier == null) {
      // No identifier found, use delegate directly
      return delegateRateLimiter.validateAsync(key, amount);
    }

    return behaviorAnalyzer.getBehaviorMultiplier(identifier)
        .thenCompose(multiplier -> {
          final int adjustedAmount = (int) Math.ceil(amount / multiplier);
          
          if (multiplier < 1.0) {
            logger.debug("Applying behavior-based multiplier {} for identifier: {}", multiplier, identifier);
          }
          
          return delegateRateLimiter.validateAsync(key, adjustedAmount);
        })
        .thenCompose(ignored -> {
          // Record the API call behavior
          final BehaviorEvent event = BehaviorEvent.create(
              identifier,
              BehaviorAnalyzer.ActionType.API_CALL,
              ipAddress != null ? ipAddress : "unknown",
              "Unknown" // User agent would need to be passed in
          );
          return behaviorAnalyzer.recordAction(event);
        })
        .exceptionally(throwable -> {
          final Throwable cause = ExceptionUtils.unwrap(throwable);
          
          // Record suspicious behavior for rate limit violations
          if (cause instanceof RateLimitExceededException) {
            final BehaviorEvent event = BehaviorEvent.create(
                identifier,
                BehaviorAnalyzer.ActionType.API_CALL,
                ipAddress != null ? ipAddress : "unknown",
                "Unknown"
            );
            behaviorAnalyzer.recordAction(event);
          }
          
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    try {
      return hasAvailablePermitsAsync(key, permits).toCompletableFuture().join();
    } catch (Exception e) {
      logger.warn("Error checking available permits for key: {}", key, e);
      return false;
    }
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final String identifier = extractIdentifier(key);
    
    if (identifier == null) {
      return delegateRateLimiter.hasAvailablePermitsAsync(key, amount);
    }

    return behaviorAnalyzer.getBehaviorMultiplier(identifier)
        .thenCompose(multiplier -> {
          final int adjustedAmount = (int) Math.ceil(amount / multiplier);
          return delegateRateLimiter.hasAvailablePermitsAsync(key, adjustedAmount);
        })
        .exceptionally(throwable -> {
          logger.warn("Error checking available permits for key: {}", key, throwable);
          return false;
        });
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
    return delegateRateLimiter.config();
  }

  private String extractIdentifier(final String key) {
    // Simple extraction logic - assumes key format like "user:123" or "account:uuid"
    if (key.contains(":")) {
      final String[] parts = key.split(":");
      for (String part : parts) {
        if (!isValidIpAddress(part) && part.length() > 0) {
          return part;
        }
      }
    } else if (!isValidIpAddress(key)) {
      return key;
    }
    return null;
  }

  private String extractIpAddress(final String key) {
    // Simple extraction logic
    if (key.contains(":")) {
      final String[] parts = key.split(":");
      for (String part : parts) {
        if (isValidIpAddress(part)) {
          return part;
        }
      }
    } else if (isValidIpAddress(key)) {
      return key;
    }
    return null;
  }

  private boolean isValidIpAddress(final String str) {
    if (str == null || str.isEmpty()) {
      return false;
    }
    
    final String[] parts = str.split("\\.");
    if (parts.length != 4) {
      return false;
    }
    
    try {
      for (String part : parts) {
        final int num = Integer.parseInt(part);
        if (num < 0 || num > 255) {
          return false;
        }
      }
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }
}