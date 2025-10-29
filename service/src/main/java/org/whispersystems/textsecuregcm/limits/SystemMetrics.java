/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

/**
 * Interface for providing system metrics to adaptive rate limiters.
 * This allows the rate limiter to adjust its behavior based on system load.
 */
public interface SystemMetrics {
  
  /**
   * Get the current CPU utilization as a percentage (0.0 to 1.0).
   * @return CPU utilization ratio
   */
  double getCpuUtilization();
  
  /**
   * Get the current memory utilization as a percentage (0.0 to 1.0).
   * @return Memory utilization ratio
   */
  double getMemoryUtilization();
  
  /**
   * Get the current number of active connections or requests.
   * @return Number of active connections
   */
  long getActiveConnections();
  
  /**
   * Get the current request rate (requests per second).
   * @return Current request rate
   */
  double getCurrentRequestRate();
  
  /**
   * Get the average response time in milliseconds.
   * @return Average response time
   */
  double getAverageResponseTime();
  
  /**
   * Get the error rate as a percentage (0.0 to 1.0).
   * @return Error rate ratio
   */
  double getErrorRate();
}