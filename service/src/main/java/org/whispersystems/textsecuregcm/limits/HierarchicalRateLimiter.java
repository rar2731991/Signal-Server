/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * A hierarchical rate limiter that applies different rate limits based on user tiers.
 * Premium users get higher rate limits than free users, enterprise users get even higher limits, etc.
 */
public class HierarchicalRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(HierarchicalRateLimiter.class);

  private final String name;
  private final Function<String, UserTier> userTierResolver;
  private final Supplier<RateLimiterConfig> baseConfigResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Clock clock;

  // Metrics
  private final Counter freeUserValidations;
  private final Counter premiumUserValidations;
  private final Counter enterpriseUserValidations;
  private final Counter internalUserValidations;

  public HierarchicalRateLimiter(
      final String name,
      final Function<String, UserTier> userTierResolver,
      final Supplier<RateLimiterConfig> baseConfigResolver,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock) {
    
    this.name = requireNonNull(name);
    this.userTierResolver = requireNonNull(userTierResolver);
    this.baseConfigResolver = requireNonNull(baseConfigResolver);
    this.validateScript = requireNonNull(validateScript);
    this.cluster = requireNonNull(cluster);
    this.retryExecutor = requireNonNull(retryExecutor);
    this.clock = requireNonNull(clock);

    // Initialize metrics
    this.freeUserValidations = Counter.builder(MetricsUtil.name(getClass(), "validations"))
        .description("Rate limit validations by user tier")
        .tag("rateLimiterName", name)
        .tag("userTier", "free")
        .register(Metrics.globalRegistry);
    
    this.premiumUserValidations = Counter.builder(MetricsUtil.name(getClass(), "validations"))
        .description("Rate limit validations by user tier")
        .tag("rateLimiterName", name)
        .tag("userTier", "premium")
        .register(Metrics.globalRegistry);
    
    this.enterpriseUserValidations = Counter.builder(MetricsUtil.name(getClass(), "validations"))
        .description("Rate limit validations by user tier")
        .tag("rateLimiterName", name)
        .tag("userTier", "enterprise")
        .register(Metrics.globalRegistry);
    
    this.internalUserValidations = Counter.builder(MetricsUtil.name(getClass(), "validations"))
        .description("Rate limit validations by user tier")
        .tag("rateLimiterName", name)
        .tag("userTier", "internal")
        .register(Metrics.globalRegistry);

    logger.info("Created hierarchical rate limiter for: {}", name);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final UserTier userTier = getUserTier(key);
    final RateLimiter tierLimiter = createTierLimiter(userTier);
    
    incrementValidationCounter(userTier);
    tierLimiter.validate(key, amount);
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    final UserTier userTier = getUserTier(key);
    final RateLimiter tierLimiter = createTierLimiter(userTier);
    
    incrementValidationCounter(userTier);
    return tierLimiter.validateAsync(key, amount);
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final UserTier userTier = getUserTier(key);
    final RateLimiter tierLimiter = createTierLimiter(userTier);
    
    return tierLimiter.hasAvailablePermits(key, permits);
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final UserTier userTier = getUserTier(key);
    final RateLimiter tierLimiter = createTierLimiter(userTier);
    
    return tierLimiter.hasAvailablePermitsAsync(key, amount);
  }

  @Override
  public void clear(final String key) {
    // Clear for all possible tiers to ensure complete cleanup
    for (final UserTier tier : UserTier.values()) {
      final RateLimiter tierLimiter = createTierLimiter(tier);
      tierLimiter.clear(key);
    }
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    // Clear for all possible tiers to ensure complete cleanup
    CompletionStage<Void> result = null;
    for (final UserTier tier : UserTier.values()) {
      final RateLimiter tierLimiter = createTierLimiter(tier);
      if (result == null) {
        result = tierLimiter.clearAsync(key);
      } else {
        result = result.thenCompose(v -> tierLimiter.clearAsync(key));
      }
    }
    return result;
  }

  @Override
  public RateLimiterConfig config() {
    // Return the base configuration (for FREE tier)
    return baseConfigResolver.get();
  }

  /**
   * Gets the configuration for a specific user tier.
   * 
   * @param userTier the user tier
   * @return the rate limiter configuration for that tier
   */
  public RateLimiterConfig getConfigForTier(final UserTier userTier) {
    final RateLimiterConfig baseConfig = baseConfigResolver.get();
    final double multiplier = userTier.getMultiplier();
    
    // Apply tier multiplier to bucket size
    final int tierBucketSize = Math.max(1, (int) (baseConfig.bucketSize() * multiplier));
    
    return new RateLimiterConfig(
        tierBucketSize,
        baseConfig.permitRegenerationDuration(),
        baseConfig.failOpen()
    );
  }

  /**
   * Resolves the user tier for a given key.
   * 
   * @param key the rate limiting key (may contain user identifier)
   * @return the user tier
   */
  private UserTier getUserTier(final String key) {
    try {
      return userTierResolver.apply(key);
    } catch (final Exception e) {
      logger.warn("Failed to resolve user tier for key: {}, defaulting to FREE", key, e);
      return UserTier.FREE;
    }
  }

  /**
   * Creates a rate limiter for a specific user tier.
   * 
   * @param userTier the user tier
   * @return a rate limiter configured for that tier
   */
  private RateLimiter createTierLimiter(final UserTier userTier) {
    final Supplier<RateLimiterConfig> tierConfigResolver = () -> getConfigForTier(userTier);
    
    return new DynamicRateLimiter(
        name + "_" + userTier.getIdentifier(),
        tierConfigResolver,
        validateScript,
        cluster,
        retryExecutor,
        clock
    );
  }

  /**
   * Increments the validation counter for the appropriate user tier.
   * 
   * @param userTier the user tier
   */
  private void incrementValidationCounter(final UserTier userTier) {
    switch (userTier) {
      case FREE -> freeUserValidations.increment();
      case PREMIUM -> premiumUserValidations.increment();
      case ENTERPRISE -> enterpriseUserValidations.increment();
      case INTERNAL -> internalUserValidations.increment();
    }
  }

  /**
   * Creates a simple user tier resolver that extracts UUID from key and looks up tier.
   * This is a utility method for common use cases.
   * 
   * @param tierLookup function to lookup tier by user UUID
   * @return a user tier resolver function
   */
  public static Function<String, UserTier> createUuidBasedResolver(final Function<UUID, UserTier> tierLookup) {
    return key -> {
      try {
        // Try to extract UUID from the key
        // Keys are often in format "uuid" or "uuid__something" or "something__uuid"
        final String[] parts = key.split("__");
        for (final String part : parts) {
          try {
            final UUID uuid = UUID.fromString(part);
            return tierLookup.apply(uuid);
          } catch (final IllegalArgumentException ignored) {
            // Not a valid UUID, try next part
          }
        }
        
        // If no UUID found in parts, try the whole key
        final UUID uuid = UUID.fromString(key);
        return tierLookup.apply(uuid);
      } catch (final Exception e) {
        // If we can't extract a UUID or lookup fails, default to FREE
        return UserTier.FREE;
      }
    };
  }
}