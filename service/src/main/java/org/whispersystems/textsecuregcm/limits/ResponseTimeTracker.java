/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tracks response times for adaptive rate limiting decisions.
 */
public class ResponseTimeTracker {

  private final AtomicLong totalResponseTime = new AtomicLong(0);
  private final AtomicLong requestCount = new AtomicLong(0);
  private final AtomicReference<Duration> cachedAverage = new AtomicReference<>(Duration.ZERO);
  private volatile long lastUpdateTime = System.currentTimeMillis();

  private static final long CACHE_DURATION_MS = 5000; // Cache average for 5 seconds

  public void recordResponseTime(final Duration responseTime) {
    totalResponseTime.addAndGet(responseTime.toNanos());
    requestCount.incrementAndGet();
    
    // Reset counters periodically to prevent overflow and keep recent data
    final long currentTime = System.currentTimeMillis();
    if (currentTime - lastUpdateTime > 60000) { // Reset every minute
      synchronized (this) {
        if (currentTime - lastUpdateTime > 60000) {
          totalResponseTime.set(0);
          requestCount.set(0);
          cachedAverage.set(Duration.ZERO);
          lastUpdateTime = currentTime;
        }
      }
    }
  }

  public Duration getAverageResponseTime() {
    final long currentTime = System.currentTimeMillis();
    final Duration cached = cachedAverage.get();
    
    // Return cached value if still fresh
    if (currentTime - lastUpdateTime < CACHE_DURATION_MS && !cached.isZero()) {
      return cached;
    }

    // Calculate new average
    final long count = requestCount.get();
    if (count == 0) {
      return Duration.ZERO;
    }

    final long totalNanos = totalResponseTime.get();
    final Duration average = Duration.ofNanos(totalNanos / count);
    cachedAverage.set(average);
    
    return average;
  }

  public void reset() {
    totalResponseTime.set(0);
    requestCount.set(0);
    cachedAverage.set(Duration.ZERO);
    lastUpdateTime = System.currentTimeMillis();
  }
}