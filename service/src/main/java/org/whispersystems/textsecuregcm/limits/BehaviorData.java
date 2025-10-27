/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Duration;

/**
 * Aggregated behavior data for risk analysis.
 */
public record BehaviorData(
    long actionCount,
    int uniqueIpCount,
    int uniqueUserAgentCount,
    boolean hasUnusualTimePatterns,
    Duration analysisWindow) {

  public static BehaviorData empty() {
    return new BehaviorData(0, 0, 0, false, Duration.ofHours(1));
  }
}