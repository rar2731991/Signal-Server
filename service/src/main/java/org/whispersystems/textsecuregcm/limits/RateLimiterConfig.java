/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import java.time.Duration;
import java.util.Optional;

public record RateLimiterConfig(
    int bucketSize, 
    Duration permitRegenerationDuration, 
    boolean failOpen,
    Optional<RateLimitingAlgorithm> algorithm,
    Optional<Integer> burstAllowance,
    Optional<Duration> adaptiveWindowDuration,
    Optional<Double> adaptiveThresholdMultiplier) {

  // Backward compatibility constructor
  public RateLimiterConfig(int bucketSize, Duration permitRegenerationDuration, boolean failOpen) {
    this(bucketSize, permitRegenerationDuration, failOpen, Optional.empty(), Optional.empty(), 
         Optional.empty(), Optional.empty());
  }

  // Constructor with algorithm selection
  public RateLimiterConfig(int bucketSize, Duration permitRegenerationDuration, boolean failOpen, 
                          RateLimitingAlgorithm algorithm) {
    this(bucketSize, permitRegenerationDuration, failOpen, Optional.of(algorithm), Optional.empty(),
         Optional.empty(), Optional.empty());
  }

  // Constructor with burst allowance
  public RateLimiterConfig(int bucketSize, Duration permitRegenerationDuration, boolean failOpen,
                          RateLimitingAlgorithm algorithm, int burstAllowance) {
    this(bucketSize, permitRegenerationDuration, failOpen, Optional.of(algorithm), 
         Optional.of(burstAllowance), Optional.empty(), Optional.empty());
  }

  public double leakRatePerMillis() {
    return 1.0 / (permitRegenerationDuration.toNanos() / 1e6);
  }

  public RateLimitingAlgorithm getAlgorithm() {
    return algorithm.orElse(RateLimitingAlgorithm.TOKEN_BUCKET);
  }

  public int getBurstAllowance() {
    return burstAllowance.orElse(0);
  }

  public Duration getAdaptiveWindowDuration() {
    return adaptiveWindowDuration.orElse(Duration.ofMinutes(5));
  }

  public double getAdaptiveThresholdMultiplier() {
    return adaptiveThresholdMultiplier.orElse(1.5);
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
  public boolean hasValidBurstAllowance() {
    return getBurstAllowance() >= 0;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidAdaptiveParameters() {
    if (getAlgorithm() == RateLimitingAlgorithm.ADAPTIVE) {
      return getAdaptiveWindowDuration().toNanos() > 0 && getAdaptiveThresholdMultiplier() > 0;
    }
    return true;
  }
}
