/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

/**
 * Enumeration of available rate limiting algorithms.
 */
public enum RateLimiterType {
  /**
   * Token bucket algorithm - allows bursts up to bucket size, then steady rate.
   * Good for APIs that need to handle occasional bursts.
   */
  TOKEN_BUCKET,
  
  /**
   * Sliding window algorithm - maintains a rolling window of requests.
   * Provides smoother rate limiting but uses more memory.
   */
  SLIDING_WINDOW,
  
  /**
   * Fixed window algorithm - resets counter at fixed intervals.
   * Simple and memory efficient but can allow bursts at window boundaries.
   */
  FIXED_WINDOW,
  
  /**
   * Adaptive algorithm - adjusts rate limits based on system load and metrics.
   * Automatically scales rate limits up or down based on conditions.
   */
  ADAPTIVE,
  
  /**
   * Hierarchical algorithm - applies multiple rate limits in sequence.
   * Useful for user + IP + global rate limiting scenarios.
   */
  HIERARCHICAL
}