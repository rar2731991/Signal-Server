/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Enhanced configuration for rate limiters supporting multiple algorithms and advanced features.
 */
public record EnhancedRateLimiterConfig(
    @JsonProperty("type") @NotNull RateLimiterType type,
    @JsonProperty("bucketSize") @Min(1) int bucketSize,
    @JsonProperty("permitRegenerationDuration") @NotNull Duration permitRegenerationDuration,
    @JsonProperty("failOpen") boolean failOpen,
    @JsonProperty("windowSize") Optional<Duration> windowSize,
    @JsonProperty("maxBurstSize") Optional<Integer> maxBurstSize,
    @JsonProperty("adaptiveConfig") Optional<AdaptiveRateLimiterConfig> adaptiveConfig,
    @JsonProperty("hierarchicalLimits") Optional<List<RateLimiterConfig>> hierarchicalLimits,
    @JsonProperty("geographicLimits") Optional<Map<String, RateLimiterConfig>> geographicLimits,
    @JsonProperty("timeBasedLimits") Optional<Map<String, RateLimiterConfig>> timeBasedLimits,
    @JsonProperty("enableLocalCache") boolean enableLocalCache,
    @JsonProperty("cacheSize") Optional<Integer> cacheSize,
    @JsonProperty("cacheTtl") Optional<Duration> cacheTtl
) {

  /**
   * Constructor with defaults for backward compatibility.
   */
  public EnhancedRateLimiterConfig(int bucketSize, Duration permitRegenerationDuration, boolean failOpen) {
    this(
        RateLimiterType.TOKEN_BUCKET,
        bucketSize,
        permitRegenerationDuration,
        failOpen,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
  }

  /**
   * Constructor for sliding window rate limiter.
   */
  public EnhancedRateLimiterConfig(
      int bucketSize,
      Duration permitRegenerationDuration,
      Duration windowSize,
      boolean failOpen) {
    this(
        RateLimiterType.SLIDING_WINDOW,
        bucketSize,
        permitRegenerationDuration,
        failOpen,
        Optional.of(windowSize),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
  }

  /**
   * Constructor for adaptive rate limiter.
   */
  public EnhancedRateLimiterConfig(
      int bucketSize,
      Duration permitRegenerationDuration,
      boolean failOpen,
      AdaptiveRateLimiterConfig adaptiveConfig) {
    this(
        RateLimiterType.ADAPTIVE,
        bucketSize,
        permitRegenerationDuration,
        failOpen,
        Optional.empty(),
        Optional.empty(),
        Optional.of(adaptiveConfig),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
  }

  public double leakRatePerMillis() {
    return 1.0 / (permitRegenerationDuration.toNanos() / 1e6);
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasPositiveRegenerationRate() {
    try {
      return permitRegenerationDuration.toNanos() > 0;
    } catch (final ArithmeticException e) {
      // The duration was too large to fit in a long, so it's definitely positive
      return true;
    }
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidWindowSize() {
    if (type == RateLimiterType.SLIDING_WINDOW || type == RateLimiterType.FIXED_WINDOW) {
      return windowSize.isPresent() && windowSize.get().toMillis() > 0;
    }
    return true;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidAdaptiveConfig() {
    if (type == RateLimiterType.ADAPTIVE) {
      return adaptiveConfig.isPresent();
    }
    return true;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidHierarchicalLimits() {
    if (type == RateLimiterType.HIERARCHICAL) {
      return hierarchicalLimits.isPresent() && !hierarchicalLimits.get().isEmpty();
    }
    return true;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidCacheConfig() {
    if (enableLocalCache) {
      return cacheSize.isPresent() && cacheSize.get() > 0 &&
             cacheTtl.isPresent() && cacheTtl.get().toMillis() > 0;
    }
    return true;
  }

  /**
   * Convert to legacy RateLimiterConfig for backward compatibility.
   */
  public RateLimiterConfig toLegacyConfig() {
    return new RateLimiterConfig(bucketSize, permitRegenerationDuration, failOpen);
  }

  /**
   * Configuration for adaptive rate limiting.
   */
  public record AdaptiveRateLimiterConfig(
      @JsonProperty("minRate") double minRate,
      @JsonProperty("maxRate") double maxRate,
      @JsonProperty("adjustmentFactor") double adjustmentFactor,
      @JsonProperty("loadThreshold") double loadThreshold,
      @JsonProperty("errorRateThreshold") double errorRateThreshold,
      @JsonProperty("adjustmentInterval") Duration adjustmentInterval
  ) {}
}