/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Duration;

/**
 * Represents a behavioral risk score for a user or IP address.
 */
public record BehaviorRiskScore(
    double riskLevel,        // 0.0 (low risk) to 1.0 (high risk)
    long actionCount,
    int uniqueIpCount,
    Duration analysisWindow) {

  public static BehaviorRiskScore neutral() {
    return new BehaviorRiskScore(0.5, 0, 1, Duration.ofHours(1));
  }

  public boolean isHighRisk(final double threshold) {
    return riskLevel >= threshold;
  }

  public boolean isLowRisk(final double threshold) {
    return riskLevel <= threshold;
  }

  @Override
  public String toString() {
    return String.format("BehaviorRiskScore{risk=%.3f, actions=%d, ips=%d, window=%s}",
        riskLevel, actionCount, uniqueIpCount, analysisWindow);
  }
}