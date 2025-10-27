/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

/**
 * Enumeration of available rate limiting algorithms.
 */
public enum RateLimitAlgorithm {
  /**
   * Token bucket algorithm - allows bursts up to bucket size, then steady rate.
   * Good for allowing occasional bursts while maintaining average rate.
   */
  TOKEN_BUCKET,
  
  /**
   * Sliding window algorithm - maintains precise rate over a sliding time window.
   * Better for strict rate enforcement but more memory intensive.
   */
  SLIDING_WINDOW,
  
  /**
   * Adaptive algorithm - dynamically adjusts rate limits based on system load.
   * Automatically tightens limits under high load and relaxes them when load decreases.
   */
  ADAPTIVE,
  
  /**
   * Fixed window algorithm - simple counter that resets at fixed intervals.
   * Most memory efficient but allows bursts at window boundaries.
   */
  FIXED_WINDOW
}