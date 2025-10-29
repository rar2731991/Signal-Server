/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

/**
 * Enumeration of available rate limiting algorithms.
 */
public enum RateLimitingAlgorithm {
  /**
   * Token bucket algorithm - allows bursts up to bucket size, then enforces steady rate.
   * Good for APIs that need to handle occasional bursts while maintaining overall rate limits.
   */
  TOKEN_BUCKET,
  
  /**
   * Sliding window algorithm - maintains precise rate limiting over a rolling time window.
   * More accurate than fixed window but requires more memory and computation.
   */
  SLIDING_WINDOW,
  
  /**
   * Fixed window algorithm - simple rate limiting over fixed time intervals.
   * Less accurate but more efficient, can allow bursts at window boundaries.
   */
  FIXED_WINDOW,
  
  /**
   * Adaptive algorithm - dynamically adjusts rate limits based on system metrics.
   * Useful for protecting against overload while maximizing throughput.
   */
  ADAPTIVE
}