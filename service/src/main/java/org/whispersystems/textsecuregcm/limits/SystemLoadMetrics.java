/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Duration;

/**
 * Represents system load metrics used for adaptive rate limiting.
 */
public record SystemLoadMetrics(
    double cpuUsage,           // 0.0 to 1.0
    double memoryUsage,        // 0.0 to 1.0
    Duration averageResponseTime) {

  @Override
  public String toString() {
    return String.format("SystemLoadMetrics{cpu=%.2f, memory=%.2f, avgResponseTime=%dms}",
        cpuUsage, memoryUsage, averageResponseTime.toMillis());
  }
}