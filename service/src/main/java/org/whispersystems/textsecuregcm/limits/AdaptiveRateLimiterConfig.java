/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import java.time.Duration;

/**
 * Configuration for adaptive rate limiter that adjusts limits based on system load.
 */
public record AdaptiveRateLimiterConfig(
    RateLimiterConfig baseConfig,
    Duration adaptationInterval,
    @DecimalMin("0.1") @DecimalMax("2.0") double minMultiplier,
    @DecimalMin("1.0") @DecimalMax("10.0") double maxMultiplier,
    @DecimalMin("0.01") double minMultiplierChange,
    @DecimalMin("0.0") @DecimalMax("1.0") double lowCpuThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double highCpuThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double highMemoryThreshold,
    Duration lowResponseTimeThreshold,
    Duration highResponseTimeThreshold,
    @DecimalMin("0.1") @DecimalMax("1.0") double highLoadMultiplier,
    @DecimalMin("1.0") @DecimalMax("5.0") double lowLoadMultiplier) {

  public static AdaptiveRateLimiterConfig defaultConfig(RateLimiterConfig baseConfig) {
    return new AdaptiveRateLimiterConfig(
        baseConfig,
        Duration.ofSeconds(30),  // adaptationInterval
        0.2,                     // minMultiplier
        5.0,                     // maxMultiplier
        0.1,                     // minMultiplierChange
        0.3,                     // lowCpuThreshold
        0.8,                     // highCpuThreshold
        0.85,                    // highMemoryThreshold
        Duration.ofMillis(100),  // lowResponseTimeThreshold
        Duration.ofMillis(1000), // highResponseTimeThreshold
        0.5,                     // highLoadMultiplier
        1.5                      // lowLoadMultiplier
    );
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidThresholds() {
    return lowCpuThreshold < highCpuThreshold &&
           lowResponseTimeThreshold.compareTo(highResponseTimeThreshold) < 0 &&
           minMultiplier < maxMultiplier &&
           highLoadMultiplier < lowLoadMultiplier;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasPositiveAdaptationInterval() {
    try {
      return adaptationInterval.toNanos() > 0;
    } catch (final ArithmeticException e) {
      return true;
    }
  }
}