/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * A rate limiter that implements circuit breaker pattern for Redis operations.
 * When Redis is experiencing issues, this limiter can fall back to local rate limiting
 * or fail-open behavior to maintain service availability.
 */
public class CircuitBreakerRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(CircuitBreakerRateLimiter.class);

  private final RateLimiter delegate;
  private final CircuitBreaker circuitBreaker;
  private final LocalRateLimitCache localCache;
  private final String name;
  private final Clock clock;
  private final boolean failOpenOnCircuitOpen;

  // Metrics
  private final Counter circuitOpenCounter;
  private final Counter circuitClosedCounter;
  private final Counter circuitHalfOpenCounter;
  private final Counter localCacheHits;
  private final Counter localCacheMisses;
  private final Counter failOpenEvents;

  public CircuitBreakerRateLimiter(
      final String name,
      final RateLimiter delegate,
      final CircuitBreakerConfig circuitBreakerConfig,
      final boolean failOpenOnCircuitOpen,
      final Clock clock) {
    
    this.name = requireNonNull(name);
    this.delegate = requireNonNull(delegate);
    this.failOpenOnCircuitOpen = failOpenOnCircuitOpen;
    this.clock = requireNonNull(clock);
    this.localCache = new LocalRateLimitCache(clock);
    
    // Create circuit breaker
    this.circuitBreaker = CircuitBreaker.of(name + "_circuit_breaker", circuitBreakerConfig);
    
    // Register circuit breaker event listeners
    circuitBreaker.getEventPublisher()
        .onStateTransition(event -> 
            logger.info("Circuit breaker state transition for {}: {} -> {}", 
                name, event.getStateTransition().getFromState(), event.getStateTransition().getToState()));
    
    // Initialize metrics
    this.circuitOpenCounter = Counter.builder(MetricsUtil.name(getClass(), "circuit", "open"))
        .description("Number of times circuit breaker opened")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.circuitClosedCounter = Counter.builder(MetricsUtil.name(getClass(), "circuit", "closed"))
        .description("Number of times circuit breaker closed")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.circuitHalfOpenCounter = Counter.builder(MetricsUtil.name(getClass(), "circuit", "halfOpen"))
        .description("Number of times circuit breaker went half-open")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.localCacheHits = Counter.builder(MetricsUtil.name(getClass(), "localCache", "hits"))
        .description("Number of local cache hits during circuit breaker open state")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.localCacheMisses = Counter.builder(MetricsUtil.name(getClass(), "localCache", "misses"))
        .description("Number of local cache misses during circuit breaker open state")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    this.failOpenEvents = Counter.builder(MetricsUtil.name(getClass(), "failOpen", "events"))
        .description("Number of fail-open events when circuit breaker is open")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
    
    // Register circuit breaker state gauge
    Gauge.builder(MetricsUtil.name(getClass(), "circuit", "state"))
        .description("Current circuit breaker state (0=CLOSED, 1=OPEN, 2=HALF_OPEN)")
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry, this, CircuitBreakerRateLimiter::getCircuitBreakerStateValue);
    
    logger.info("Created circuit breaker rate limiter for: {} with failOpen={}", name, failOpenOnCircuitOpen);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final Supplier<Void> validation = () -> {
      try {
        delegate.validate(key, amount);
        return null;
      } catch (final RateLimitExceededException e) {
        throw new RuntimeException(e);
      }
    };

    try {
      circuitBreaker.executeSupplier(validation);
    } catch (final RuntimeException e) {
      if (e.getCause() instanceof RateLimitExceededException rateLimitException) {
        throw rateLimitException;
      }
      
      // Circuit breaker is open or other error occurred
      handleCircuitBreakerOpen(key, amount);
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    return circuitBreaker.executeCompletionStage(() -> delegate.validateAsync(key, amount))
        .exceptionally(throwable -> {
          // Handle circuit breaker open state
          try {
            handleCircuitBreakerOpen(key, amount);
            return null;
          } catch (final RateLimitExceededException e) {
            throw new RuntimeException(e);
          }
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final Supplier<Boolean> check = () -> delegate.hasAvailablePermits(key, permits);
    
    try {
      return circuitBreaker.executeSupplier(check);
    } catch (final Exception e) {
      // Circuit breaker is open, use local cache or fail open
      return handleCircuitBreakerOpenForCheck(key, permits);
    }
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    return circuitBreaker.executeCompletionStage(() -> delegate.hasAvailablePermitsAsync(key, amount))
        .exceptionally(throwable -> handleCircuitBreakerOpenForCheck(key, amount));
  }

  @Override
  public void clear(final String key) {
    final Supplier<Void> clear = () -> {
      delegate.clear(key);
      return null;
    };
    
    try {
      circuitBreaker.executeSupplier(clear);
    } catch (final Exception e) {
      logger.warn("Failed to clear rate limit for key {} due to circuit breaker state", key);
    }
    
    // Always clear from local cache
    localCache.clear(key);
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    localCache.clear(key);
    return circuitBreaker.executeCompletionStage(() -> delegate.clearAsync(key))
        .exceptionally(throwable -> {
          logger.warn("Failed to clear rate limit for key {} due to circuit breaker state", key);
          return null;
        });
  }

  @Override
  public RateLimiterConfig config() {
    return delegate.config();
  }

  /**
   * Gets the current circuit breaker state.
   * 
   * @return the circuit breaker state
   */
  public CircuitBreaker.State getCircuitBreakerState() {
    return circuitBreaker.getState();
  }

  /**
   * Gets the circuit breaker metrics.
   * 
   * @return the circuit breaker metrics
   */
  public CircuitBreaker.Metrics getCircuitBreakerMetrics() {
    return circuitBreaker.getMetrics();
  }

  /**
   * Handles the case when circuit breaker is open for validation operations.
   * 
   * @param key the rate limiting key
   * @param amount the number of permits requested
   * @throws RateLimitExceededException if rate limit should be enforced
   */
  private void handleCircuitBreakerOpen(final String key, final int amount) throws RateLimitExceededException {
    if (failOpenOnCircuitOpen) {
      // Fail open: allow the request
      failOpenEvents.increment();
      logger.debug("Circuit breaker open for {}, failing open for key: {}", name, key);
      return;
    }
    
    // Use local cache for rate limiting
    if (localCache.tryConsume(key, amount, config())) {
      localCacheHits.increment();
      logger.debug("Circuit breaker open for {}, local cache allowed request for key: {}", name, key);
    } else {
      localCacheMisses.increment();
      logger.debug("Circuit breaker open for {}, local cache denied request for key: {}", name, key);
      throw new RateLimitExceededException(Duration.ofMinutes(1)); // Conservative retry time
    }
  }

  /**
   * Handles the case when circuit breaker is open for check operations.
   * 
   * @param key the rate limiting key
   * @param permits the number of permits to check
   * @return true if permits are available or fail-open is enabled
   */
  private boolean handleCircuitBreakerOpenForCheck(final String key, final int permits) {
    if (failOpenOnCircuitOpen) {
      failOpenEvents.increment();
      return true;
    }
    
    final boolean available = localCache.hasAvailable(key, permits, config());
    if (available) {
      localCacheHits.increment();
    } else {
      localCacheMisses.increment();
    }
    
    return available;
  }

  /**
   * Gets the circuit breaker state as a numeric value for metrics.
   * 
   * @return 0 for CLOSED, 1 for OPEN, 2 for HALF_OPEN
   */
  private double getCircuitBreakerStateValue() {
    return switch (circuitBreaker.getState()) {
      case CLOSED -> 0.0;
      case OPEN -> 1.0;
      case HALF_OPEN -> 2.0;
      default -> -1.0;
    };
  }

  /**
   * Local in-memory cache for rate limiting when Redis is unavailable.
   * This provides basic rate limiting functionality as a fallback.
   */
  private static class LocalRateLimitCache {
    private final Clock clock;
    private final ConcurrentMap<String, LocalBucket> buckets;
    private final AtomicLong lastCleanup;
    
    private static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(5);
    private static final Duration BUCKET_EXPIRY = Duration.ofMinutes(10);

    LocalRateLimitCache(final Clock clock) {
      this.clock = clock;
      this.buckets = new ConcurrentHashMap<>();
      this.lastCleanup = new AtomicLong(clock.millis());
    }

    boolean tryConsume(final String key, final int amount, final RateLimiterConfig config) {
      cleanupIfNeeded();
      final LocalBucket bucket = getBucket(key, config);
      return bucket.tryConsume(amount);
    }

    boolean hasAvailable(final String key, final int permits, final RateLimiterConfig config) {
      cleanupIfNeeded();
      final LocalBucket bucket = getBucket(key, config);
      return bucket.hasAvailable(permits);
    }

    void clear(final String key) {
      buckets.remove(key);
    }

    private LocalBucket getBucket(final String key, final RateLimiterConfig config) {
      return buckets.computeIfAbsent(key, k -> new LocalBucket(config, clock));
    }

    private void cleanupIfNeeded() {
      final long now = clock.millis();
      final long lastCleanupTime = lastCleanup.get();
      
      if (now - lastCleanupTime > CLEANUP_INTERVAL.toMillis()) {
        if (lastCleanup.compareAndSet(lastCleanupTime, now)) {
          cleanup();
        }
      }
    }

    private void cleanup() {
      final Instant cutoff = clock.instant().minus(BUCKET_EXPIRY);
      buckets.entrySet().removeIf(entry -> entry.getValue().getLastAccessTime().isBefore(cutoff));
    }
  }

  /**
   * Local bucket for in-memory rate limiting.
   */
  private static class LocalBucket {
    private final RateLimiterConfig config;
    private final Clock clock;
    private final AtomicLong tokens;
    private final AtomicLong lastRefillTime;
    private final AtomicLong lastAccessTime;

    LocalBucket(final RateLimiterConfig config, final Clock clock) {
      this.config = config;
      this.clock = clock;
      this.tokens = new AtomicLong(config.bucketSize());
      this.lastRefillTime = new AtomicLong(clock.millis());
      this.lastAccessTime = new AtomicLong(clock.millis());
    }

    boolean tryConsume(final int amount) {
      lastAccessTime.set(clock.millis());
      refill();
      
      return tokens.updateAndGet(current -> {
        if (current >= amount) {
          return current - amount;
        } else {
          return current; // Not enough tokens
        }
      }) >= 0;
    }

    boolean hasAvailable(final int permits) {
      lastAccessTime.set(clock.millis());
      refill();
      return tokens.get() >= permits;
    }

    Instant getLastAccessTime() {
      return Instant.ofEpochMilli(lastAccessTime.get());
    }

    private void refill() {
      final long now = clock.millis();
      final long lastRefill = lastRefillTime.get();
      final long timeSinceRefill = now - lastRefill;
      
      if (timeSinceRefill > 0) {
        final double tokensToAdd = timeSinceRefill * config.leakRatePerMillis();
        final long newTokens = Math.min(config.bucketSize(), (long) (tokens.get() + tokensToAdd));
        
        if (tokens.compareAndSet(tokens.get(), newTokens)) {
          lastRefillTime.set(now);
        }
      }
    }
  }
}