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
 * Configuration for IP reputation tracking and scoring.
 */
public record IpReputationConfig(
    double minScore,
    double maxScore,
    double neutralScore,
    @DecimalMin("0.0") double decayRate,
    @DecimalMin("0.0") @DecimalMax("1.0") double badReputationThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double goodReputationThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double strictLimitsThreshold,
    @DecimalMin("0.1") @DecimalMax("1.0") double badReputationMultiplier,
    @DecimalMin("1.0") @DecimalMax("5.0") double goodReputationMultiplier,
    @DecimalMin("1.0") double goodBehaviorScoreBonus,
    Duration dataRetentionPeriod,
    Duration cleanupInterval) {

  public static IpReputationConfig defaultConfig() {
    return new IpReputationConfig(
        -100.0,                  // minScore
        100.0,                   // maxScore
        0.0,                     // neutralScore
        0.01,                    // decayRate (1% per hour)
        0.3,                     // badReputationThreshold
        0.7,                     // goodReputationThreshold
        0.4,                     // strictLimitsThreshold
        0.3,                     // badReputationMultiplier
        1.5,                     // goodReputationMultiplier
        2.0,                     // goodBehaviorScoreBonus
        Duration.ofDays(30),     // dataRetentionPeriod
        Duration.ofHours(6)      // cleanupInterval
    );
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidScoreRange() {
    return minScore < neutralScore && neutralScore < maxScore;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidThresholds() {
    return badReputationThreshold < goodReputationThreshold &&
           badReputationMultiplier < goodReputationMultiplier;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasPositiveDurations() {
    try {
      return dataRetentionPeriod.toNanos() > 0 && cleanupInterval.toNanos() > 0;
    } catch (final ArithmeticException e) {
      return true;
    }
  }
}