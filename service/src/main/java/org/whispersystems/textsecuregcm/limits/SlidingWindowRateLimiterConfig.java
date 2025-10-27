/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import java.time.Duration;

/**
 * Configuration for sliding window rate limiter.
 * Defines the maximum number of requests allowed within a sliding time window.
 */
public record SlidingWindowRateLimiterConfig(
    @Min(1) int maxRequests,
    Duration windowDuration,
    boolean failOpen) {

  /**
   * Calculate the average rate per second for this configuration.
   */
  public double averageRatePerSecond() {
    return (double) maxRequests / windowDuration.toSeconds();
  }

  /**
   * Calculate the average rate per millisecond for this configuration.
   */
  public double averageRatePerMillis() {
    return (double) maxRequests / windowDuration.toMillis();
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasPositiveWindowDuration() {
    try {
      return windowDuration.toNanos() > 0;
    } catch (final ArithmeticException e) {
      // The duration was too large to fit in a long, so it's definitely positive
      return true;
    }
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasReasonableWindowSize() {
    // Window should be at least 1 second and at most 24 hours
    final long windowSeconds = windowDuration.toSeconds();
    return windowSeconds >= 1 && windowSeconds <= 86400;
  }

  @AssertTrue
  @Schema(hidden = true)
  public boolean hasReasonableRequestRate() {
    // Ensure the rate is not too high (more than 10000 requests per second)
    return averageRatePerSecond() <= 10000.0;
  }
}