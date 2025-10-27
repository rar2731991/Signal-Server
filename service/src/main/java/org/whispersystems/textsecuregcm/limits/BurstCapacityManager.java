/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * Manages burst capacity for rate limiters, allowing short-term bursts of activity
 * while maintaining long-term rate limits. This implements a dual-bucket system
 * where users have both regular tokens and burst tokens.
 */
public class BurstCapacityManager {

  private static final Logger logger = LoggerFactory.getLogger(BurstCapacityManager.class);

  private final Clock clock;
  private final ScheduledExecutorService cleanupExecutor;
  private final ConcurrentMap<String, BurstBucket> burstBuckets;
  
  // Configuration
  private final int maxBurstSize;
  private final Duration burstRefillDuration;
  private final Duration bucketExpirationTime;
  
  // Metrics
  private final Counter burstTokensUsed;
  private final Counter burstTokensRefilled;
  private final AtomicInteger activeBuckets;

  public BurstCapacityManager(
      final int maxBurstSize,
      final Duration burstRefillDuration,
      final Duration bucketExpirationTime,
      final Clock clock,
      final ScheduledExecutorService cleanupExecutor) {
    
    this.maxBurstSize = maxBurstSize;
    this.burstRefillDuration = requireNonNull(burstRefillDuration);
    this.bucketExpirationTime = requireNonNull(bucketExpirationTime);
    this.clock = requireNonNull(clock);
    this.cleanupExecutor = requireNonNull(cleanupExecutor);
    this.burstBuckets = new ConcurrentHashMap<>();
    this.activeBuckets = new AtomicInteger(0);
    
    // Initialize metrics
    this.burstTokensUsed = Counter.builder(MetricsUtil.name(getClass(), "tokensUsed"))
        .description("Number of burst tokens used")
        .register(Metrics.globalRegistry);
    
    this.burstTokensRefilled = Counter.builder(MetricsUtil.name(getClass(), "tokensRefilled"))
        .description("Number of burst tokens refilled")
        .register(Metrics.globalRegistry);
    
    Gauge.builder(MetricsUtil.name(getClass(), "activeBuckets"))
        .description("Number of active burst buckets")
        .register(Metrics.globalRegistry, this.activeBuckets, AtomicInteger::get);
    
    // Schedule periodic cleanup of expired buckets
    cleanupExecutor.scheduleAtFixedRate(
        this::cleanupExpiredBuckets,
        bucketExpirationTime.toMinutes(),
        bucketExpirationTime.toMinutes(),
        TimeUnit.MINUTES
    );
    
    logger.info("Created BurstCapacityManager with maxBurstSize={}, refillDuration={}, expirationTime={}",
        maxBurstSize, burstRefillDuration, bucketExpirationTime);
  }

  /**
   * Attempts to consume burst tokens for the given key.
   * 
   * @param key the rate limiting key
   * @param amount the number of tokens to consume
   * @return true if the tokens were successfully consumed, false otherwise
   */
  public boolean tryConsumeBurstTokens(final String key, final int amount) {
    if (amount <= 0) {
      return true;
    }
    
    final BurstBucket bucket = getBurstBucket(key);
    final boolean consumed = bucket.tryConsume(amount);
    
    if (consumed) {
      burstTokensUsed.increment(amount);
    }
    
    return consumed;
  }

  /**
   * Checks if the specified number of burst tokens are available without consuming them.
   * 
   * @param key the rate limiting key
   * @param amount the number of tokens to check
   * @return true if the tokens are available, false otherwise
   */
  public boolean hasAvailableBurstTokens(final String key, final int amount) {
    if (amount <= 0) {
      return true;
    }
    
    final BurstBucket bucket = getBurstBucket(key);
    return bucket.hasAvailable(amount);
  }

  /**
   * Gets the current number of available burst tokens for a key.
   * 
   * @param key the rate limiting key
   * @return the number of available burst tokens
   */
  public int getAvailableBurstTokens(final String key) {
    final BurstBucket bucket = getBurstBucket(key);
    return bucket.getAvailable();
  }

  /**
   * Clears all burst tokens for a key.
   * 
   * @param key the rate limiting key
   */
  public void clearBurstTokens(final String key) {
    burstBuckets.remove(key);
  }

  /**
   * Gets or creates a burst bucket for the given key.
   * 
   * @param key the rate limiting key
   * @return the burst bucket
   */
  private BurstBucket getBurstBucket(final String key) {
    return burstBuckets.computeIfAbsent(key, k -> {
      activeBuckets.incrementAndGet();
      return new BurstBucket(maxBurstSize, burstRefillDuration, clock);
    });
  }

  /**
   * Cleans up expired burst buckets to prevent memory leaks.
   */
  private void cleanupExpiredBuckets() {
    final Instant cutoff = clock.instant().minus(bucketExpirationTime);
    final int initialSize = burstBuckets.size();
    
    burstBuckets.entrySet().removeIf(entry -> {
      final boolean expired = entry.getValue().getLastAccessTime().isBefore(cutoff);
      if (expired) {
        activeBuckets.decrementAndGet();
      }
      return expired;
    });
    
    final int removedCount = initialSize - burstBuckets.size();
    if (removedCount > 0) {
      logger.debug("Cleaned up {} expired burst buckets", removedCount);
    }
  }

  /**
   * Individual burst bucket that manages tokens for a specific key.
   */
  private class BurstBucket {
    private final int maxTokens;
    private final Duration refillDuration;
    private final Clock clock;
    private final AtomicInteger availableTokens;
    private final AtomicLong lastRefillTime;
    private final AtomicLong lastAccessTime;

    BurstBucket(final int maxTokens, final Duration refillDuration, final Clock clock) {
      this.maxTokens = maxTokens;
      this.refillDuration = refillDuration;
      this.clock = clock;
      this.availableTokens = new AtomicInteger(maxTokens);
      this.lastRefillTime = new AtomicLong(clock.millis());
      this.lastAccessTime = new AtomicLong(clock.millis());
    }

    boolean tryConsume(final int amount) {
      updateLastAccessTime();
      refillTokens();
      
      return availableTokens.updateAndGet(current -> {
        if (current >= amount) {
          return current - amount;
        } else {
          return current; // Not enough tokens, don't consume
        }
      }) >= 0;
    }

    boolean hasAvailable(final int amount) {
      updateLastAccessTime();
      refillTokens();
      return availableTokens.get() >= amount;
    }

    int getAvailable() {
      updateLastAccessTime();
      refillTokens();
      return availableTokens.get();
    }

    Instant getLastAccessTime() {
      return Instant.ofEpochMilli(lastAccessTime.get());
    }

    private void updateLastAccessTime() {
      lastAccessTime.set(clock.millis());
    }

    private void refillTokens() {
      final long now = clock.millis();
      final long lastRefill = lastRefillTime.get();
      final long timeSinceRefill = now - lastRefill;
      
      if (timeSinceRefill >= refillDuration.toMillis()) {
        // Calculate how many refill periods have passed
        final long refillPeriods = timeSinceRefill / refillDuration.toMillis();
        
        // Refill tokens (but don't exceed max)
        final int tokensToAdd = (int) Math.min(refillPeriods, maxTokens);
        if (tokensToAdd > 0) {
          final int oldTokens = availableTokens.getAndUpdate(current -> Math.min(maxTokens, current + tokensToAdd));
          final int actualTokensAdded = Math.min(maxTokens, oldTokens + tokensToAdd) - oldTokens;
          
          if (actualTokensAdded > 0) {
            burstTokensRefilled.increment(actualTokensAdded);
          }
          
          // Update last refill time
          lastRefillTime.set(now);
        }
      }
    }
  }
}