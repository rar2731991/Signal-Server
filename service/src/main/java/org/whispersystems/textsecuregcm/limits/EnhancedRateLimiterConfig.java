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
import java.util.Optional;

/**
 * Enhanced configuration for rate limiters supporting multiple algorithms and advanced features.
 */
public record EnhancedRateLimiterConfig(
    @JsonProperty("algorithm") @NotNull RateLimitAlgorithm algorithm,
    @JsonProperty("bucketSize") @Min(1) int bucketSize,
    @JsonProperty("permitRegenerationDuration") @NotNull Duration permitRegenerationDuration,
    @JsonProperty("failOpen") boolean failOpen,
    @JsonProperty("windowSize") Optional<Duration> windowSize,
    @JsonProperty("windowPrecision") Optional<Integer> windowPrecision,
    @JsonProperty("burstCapacity") Optional<Integer> burstCapacity,
    @JsonProperty("adaptiveConfig") Optional<AdaptiveRateLimitConfig> adaptiveConfig,
    @JsonProperty("exemptionConfig") Optional<ExemptionConfig> exemptionConfig
) {

  /**
   * Creates a basic token bucket configuration (backward compatibility).
   */
  public static EnhancedRateLimiterConfig tokenBucket(int bucketSize, Duration permitRegenerationDuration, boolean failOpen) {
    return new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.TOKEN_BUCKET,
        bucketSize,
        permitRegenerationDuration,
        failOpen,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty()
    );
  }

  /**
   * Creates a sliding window configuration.
   */
  public static EnhancedRateLimiterConfig slidingWindow(
      int maxRequests, 
      Duration windowSize, 
      int windowPrecision, 
      boolean failOpen) {
    return new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.SLIDING_WINDOW,
        maxRequests,
        windowSize.dividedBy(windowPrecision), // Calculate permit regeneration duration
        failOpen,
        Optional.of(windowSize),
        Optional.of(windowPrecision),
        Optional.empty(),
        Optional.empty(),
        Optional.empty()
    );
  }

  /**
   * Creates an adaptive rate limiting configuration.
   */
  public static EnhancedRateLimiterConfig adaptive(
      int baseBucketSize,
      Duration basePermitRegenerationDuration,
      boolean failOpen,
      AdaptiveRateLimitConfig adaptiveConfig) {
    return new EnhancedRateLimiterConfig(
        RateLimitAlgorithm.ADAPTIVE,
        baseBucketSize,
        basePermitRegenerationDuration,
        failOpen,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.of(adaptiveConfig),
        Optional.empty()
    );
  }

  /**
   * Converts to legacy RateLimiterConfig for backward compatibility.
   */
  public RateLimiterConfig toLegacyConfig() {
    return new RateLimiterConfig(bucketSize, permitRegenerationDuration, failOpen);
  }

  /**
   * Creates from legacy RateLimiterConfig.
   */
  public static EnhancedRateLimiterConfig fromLegacyConfig(RateLimiterConfig legacyConfig) {
    return tokenBucket(
        legacyConfig.bucketSize(),
        legacyConfig.permitRegenerationDuration(),
        legacyConfig.failOpen()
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
  public boolean hasValidWindowConfiguration() {
    if (algorithm == RateLimitAlgorithm.SLIDING_WINDOW) {
      return windowSize.isPresent() && windowPrecision.isPresent() && windowPrecision.get() > 0;
    }
    return true;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidAdaptiveConfiguration() {
    if (algorithm == RateLimitAlgorithm.ADAPTIVE) {
      return adaptiveConfig.isPresent();
    }
    return true;
  }

  /**
   * Configuration for adaptive rate limiting behavior.
   */
  public record AdaptiveRateLimitConfig(
      @JsonProperty("loadThresholdHigh") double loadThresholdHigh,
      @JsonProperty("loadThresholdLow") double loadThresholdLow,
      @JsonProperty("adjustmentFactor") double adjustmentFactor,
      @JsonProperty("minBucketSize") int minBucketSize,
      @JsonProperty("maxBucketSize") int maxBucketSize,
      @JsonProperty("adjustmentInterval") Duration adjustmentInterval
  ) {
    public static AdaptiveRateLimitConfig defaultConfig() {
      return new AdaptiveRateLimitConfig(
          0.8, // High load threshold (80%)
          0.3, // Low load threshold (30%)
          0.5, // Adjustment factor (50% change)
          1,   // Minimum bucket size
          1000, // Maximum bucket size
          Duration.ofMinutes(1) // Adjustment interval
      );
    }
  }

  /**
   * Configuration for rate limit exemptions.
   */
  public record ExemptionConfig(
      @JsonProperty("whitelistedKeys") java.util.Set<String> whitelistedKeys,
      @JsonProperty("blacklistedKeys") java.util.Set<String> blacklistedKeys,
      @JsonProperty("exemptionDuration") Optional<Duration> exemptionDuration
  ) {
    public static ExemptionConfig empty() {
      return new ExemptionConfig(
          java.util.Set.of(),
          java.util.Set.of(),
          Optional.empty()
      );
    }
  }
}