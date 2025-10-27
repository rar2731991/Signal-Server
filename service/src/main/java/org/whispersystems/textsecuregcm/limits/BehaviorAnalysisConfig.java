/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Positive;
import java.time.Duration;

/**
 * Configuration for behavior analysis and suspicious pattern detection.
 */
public record BehaviorAnalysisConfig(
    Duration analysisWindow,
    Duration analysisInterval,
    Duration dataRetentionPeriod,
    Duration patternCacheRetention,
    @Positive int maxHistorySize,
    @Positive int rapidActionThreshold,
    Duration rapidActionWindow,
    @Positive int nightTimeActionThreshold,
    @Positive int highActivityThreshold,
    @Positive int maxUniqueIpsThreshold,
    @Positive int maxUserAgentsThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double lowRiskThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double mediumRiskThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double highRiskThreshold,
    @DecimalMin("0.0") @DecimalMax("1.0") double suspiciousThreshold,
    @DecimalMin("0.1") @DecimalMax("1.0") double highRiskMultiplier,
    @DecimalMin("0.5") @DecimalMax("1.0") double mediumRiskMultiplier,
    @DecimalMin("1.0") @DecimalMax("3.0") double lowRiskMultiplier) {

  public static BehaviorAnalysisConfig defaultConfig() {
    return new BehaviorAnalysisConfig(
        Duration.ofHours(1),     // analysisWindow
        Duration.ofMinutes(5),   // analysisInterval
        Duration.ofDays(7),      // dataRetentionPeriod
        Duration.ofHours(2),     // patternCacheRetention
        1000,                    // maxHistorySize
        10,                      // rapidActionThreshold
        Duration.ofMinutes(1),   // rapidActionWindow
        5,                       // nightTimeActionThreshold
        100,                     // highActivityThreshold
        5,                       // maxUniqueIpsThreshold
        3,                       // maxUserAgentsThreshold
        0.2,                     // lowRiskThreshold
        0.5,                     // mediumRiskThreshold
        0.8,                     // highRiskThreshold
        0.7,                     // suspiciousThreshold
        0.2,                     // highRiskMultiplier
        0.6,                     // mediumRiskMultiplier
        1.5                      // lowRiskMultiplier
    );
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasValidThresholds() {
    return lowRiskThreshold < mediumRiskThreshold &&
           mediumRiskThreshold < highRiskThreshold &&
           highRiskMultiplier < mediumRiskMultiplier &&
           mediumRiskMultiplier < lowRiskMultiplier;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasPositiveDurations() {
    try {
      return analysisWindow.toNanos() > 0 &&
             analysisInterval.toNanos() > 0 &&
             dataRetentionPeriod.toNanos() > 0 &&
             patternCacheRetention.toNanos() > 0 &&
             rapidActionWindow.toNanos() > 0;
    } catch (final ArithmeticException e) {
      return true;
    }
  }
}