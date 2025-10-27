/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Instant;

/**
 * Represents the reputation score for an IP address.
 */
public record IpReputationScore(
    double score,           // 0.0 (worst) to 1.0 (best)
    long violationCount,
    Instant lastUpdate) {

  public static IpReputationScore neutral() {
    return new IpReputationScore(0.5, 0, Instant.now());
  }

  public boolean isGoodReputation(final double threshold) {
    return score >= threshold;
  }

  public boolean isBadReputation(final double threshold) {
    return score <= threshold;
  }

  @Override
  public String toString() {
    return String.format("IpReputationScore{score=%.3f, violations=%d, lastUpdate=%s}",
        score, violationCount, lastUpdate);
  }
}