/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Positive;
import java.time.Duration;

/**
 * Configuration for sliding window rate limiter.
 * Defines the maximum number of requests allowed within a sliding time window.
 */
public record SlidingWindowRateLimiterConfig(
    @Positive int maxRequests,
    Duration windowDuration,
    boolean failOpen) {

  public double requestsPerSecond() {
    return (double) maxRequests / windowDuration.toSeconds();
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
  public boolean hasReasonableWindowDuration() {
    // Window duration should be at least 1 second and at most 1 day
    return windowDuration.compareTo(Duration.ofSeconds(1)) >= 0 &&
           windowDuration.compareTo(Duration.ofDays(1)) <= 0;
  }
}