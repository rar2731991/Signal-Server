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
 * A composite rate limiter that combines multiple rate limiting algorithms and features.
 * This allows for sophisticated rate limiting strategies that adapt based on various factors.
 */
public class CompositeRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(CompositeRateLimiter.class);

  private final String name;
  private final EnhancedRateLimiterFactory.CompositeRateLimiterConfig config;
  private final RateLimiter primaryRateLimiter;
  private final IpReputationService ipReputationService;
  private final BehaviorAnalyzer behaviorAnalyzer;
  private final EnhancedRateLimiterFactory factory;
  private final Clock clock;

  public CompositeRateLimiter(
      final String name,
      final EnhancedRateLimiterFactory.CompositeRateLimiterConfig config,
      final EnhancedRateLimiterFactory factory,
      final IpReputationService ipReputationService,
      final BehaviorAnalyzer behaviorAnalyzer,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.config = requireNonNull(config);
    this.factory = requireNonNull(factory);
    this.ipReputationService = requireNonNull(ipReputationService);
    this.behaviorAnalyzer = requireNonNull(behaviorAnalyzer);
    this.clock = requireNonNull(clock);

    // Build the primary rate limiter based on configuration
    this.primaryRateLimiter = buildPrimaryRateLimiter(factory);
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
    // Extract IP address from key if possible (assuming format like "ip:192.168.1.1" or just IP)
    final String ipAddress = extractIpAddress(key);
    final String identifier = extractIdentifier(key);

    return getEffectiveMultiplier(ipAddress, identifier)
        .thenCompose(multiplier -> {
          final int adjustedAmount = (int) Math.ceil(amount / multiplier);
          return primaryRateLimiter.validateAsync(key, adjustedAmount);
        })
        .thenCompose(ignored -> {
          // Record successful behavior if enabled
          if (config.isEnableBehaviorAnalysis() && identifier != null) {
            final BehaviorEvent event = BehaviorEvent.create(
                identifier,
                BehaviorAnalyzer.ActionType.API_CALL,
                ipAddress,
                "Unknown" // User agent would need to be passed in
            );
            return behaviorAnalyzer.recordAction(event).thenRun(() -> {});
          }
          return CompletableFuture.completedFuture((Void) null);
        })
        .exceptionally(throwable -> {
          final Throwable cause = ExceptionUtils.unwrap(throwable);
          
          // Record violations for reputation and behavior analysis
          if (cause instanceof RateLimitExceededException && ipAddress != null) {
            if (config.isEnableIpReputation()) {
              ipReputationService.recordViolation(ipAddress, 
                  IpReputationService.ViolationType.RATE_LIMIT_EXCEEDED);
            }
            
            if (config.isEnableBehaviorAnalysis() && identifier != null) {
              final BehaviorEvent event = BehaviorEvent.create(
                  identifier,
                  BehaviorAnalyzer.ActionType.API_CALL,
                  ipAddress,
                  "Unknown"
              );
              behaviorAnalyzer.recordAction(event);
            }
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
    final String ipAddress = extractIpAddress(key);
    final String identifier = extractIdentifier(key);

    return getEffectiveMultiplier(ipAddress, identifier)
        .thenCompose(multiplier -> {
          final int adjustedAmount = (int) Math.ceil(amount / multiplier);
          return primaryRateLimiter.hasAvailablePermitsAsync(key, adjustedAmount);
        })
        .exceptionally(throwable -> {
          logger.warn("Error checking available permits for key: {}", key, throwable);
          return false;
        });
  }

  @Override
  public void clear(final String key) {
    primaryRateLimiter.clear(key);
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return primaryRateLimiter.clearAsync(key);
  }

  @Override
  public RateLimiterConfig config() {
    return primaryRateLimiter.config();
  }

  private RateLimiter buildPrimaryRateLimiter(final EnhancedRateLimiterFactory factory) {
    RateLimiter rateLimiter;

    if (config.isEnableSlidingWindow()) {
      rateLimiter = factory.createSlidingWindowRateLimiter(
          name + "-sliding-window",
          config.getSlidingWindowConfig()
      );
    } else {
      // Use a basic dynamic rate limiter as fallback
      rateLimiter = new DynamicRateLimiter(
          name + "-basic",
          () -> config.getBaseConfig(),
          BaseRateLimiters.defaultScript(this.factory.redisClient),
          this.factory.redisClient,
          this.factory.scheduler,
          clock
      );
    }

    if (config.isEnableAdaptive()) {
      rateLimiter = factory.createAdaptiveRateLimiter(
          name + "-adaptive",
          rateLimiter,
          config.getAdaptiveConfig()
      );
    }

    return rateLimiter;
  }

  private CompletionStage<Double> getEffectiveMultiplier(final String ipAddress, final String identifier) {
    CompletionStage<Double> reputationMultiplier = CompletableFuture.completedFuture(1.0);
    CompletionStage<Double> behaviorMultiplier = CompletableFuture.completedFuture(1.0);

    if (config.isEnableIpReputation() && ipAddress != null) {
      reputationMultiplier = ipReputationService.getRateLimitMultiplier(ipAddress);
    }

    if (config.isEnableBehaviorAnalysis() && identifier != null) {
      behaviorMultiplier = behaviorAnalyzer.getBehaviorMultiplier(identifier);
    }

    return reputationMultiplier.thenCombine(behaviorMultiplier, (repMult, behMult) -> {
      // Use the most restrictive multiplier
      final double effectiveMultiplier = Math.min(repMult, behMult);
      
      if (effectiveMultiplier < 1.0) {
        logger.debug("Applying restrictive multiplier {} for key with IP: {}, identifier: {}",
            effectiveMultiplier, ipAddress, identifier);
      }
      
      return effectiveMultiplier;
    });
  }

  private String extractIpAddress(final String key) {
    // Simple extraction logic - in practice, this would be more sophisticated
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

  private String extractIdentifier(final String key) {
    // Simple extraction logic - in practice, this would be more sophisticated
    if (key.contains(":")) {
      final String[] parts = key.split(":");
      for (String part : parts) {
        if (!isValidIpAddress(part) && part.length() > 0) {
          return part;
        }
      }
    }
    return null;
  }

  private boolean isValidIpAddress(final String str) {
    // Simple IP address validation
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