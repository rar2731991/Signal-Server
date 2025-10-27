/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Instant;

/**
 * Internal data structure for IP reputation information stored in Redis.
 */
public record IpReputationData(
    double score,
    Instant lastUpdate,
    long violationCount) {

  public static IpReputationData defaultData() {
    return new IpReputationData(0.0, Instant.now(), 0);
  }
}