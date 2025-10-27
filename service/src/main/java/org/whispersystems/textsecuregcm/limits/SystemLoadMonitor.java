/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Monitors system load metrics for adaptive rate limiting.
 */
public class SystemLoadMonitor {

  private static final Logger logger = LoggerFactory.getLogger(SystemLoadMonitor.class);

  private final OperatingSystemMXBean osBean;
  private final MemoryMXBean memoryBean;
  private final AtomicReference<SystemLoadMetrics> currentMetrics;
  private final ResponseTimeTracker responseTimeTracker;

  public SystemLoadMonitor(
      final ScheduledExecutorService scheduler,
      final ResponseTimeTracker responseTimeTracker) {
    this.osBean = ManagementFactory.getOperatingSystemMXBean();
    this.memoryBean = ManagementFactory.getMemoryMXBean();
    this.responseTimeTracker = responseTimeTracker;
    this.currentMetrics = new AtomicReference<>(new SystemLoadMetrics(0.0, 0.0, Duration.ZERO));

    // Schedule periodic metric collection
    scheduler.scheduleAtFixedRate(this::updateMetrics, 0, 10, TimeUnit.SECONDS);
  }

  public SystemLoadMetrics getCurrentMetrics() {
    return currentMetrics.get();
  }

  private void updateMetrics() {
    try {
      final double cpuUsage = getCpuUsage();
      final double memoryUsage = getMemoryUsage();
      final Duration avgResponseTime = responseTimeTracker.getAverageResponseTime();

      final SystemLoadMetrics metrics = new SystemLoadMetrics(cpuUsage, memoryUsage, avgResponseTime);
      currentMetrics.set(metrics);

      logger.debug("Updated system load metrics: {}", metrics);
    } catch (Exception e) {
      logger.warn("Failed to update system load metrics", e);
    }
  }

  private double getCpuUsage() {
    // Get system CPU load (0.0 to 1.0)
    double cpuLoad = osBean.getSystemCpuLoad();
    if (cpuLoad < 0) {
      // CPU load not available, use process CPU load as fallback
      cpuLoad = osBean.getProcessCpuLoad();
    }
    return Math.max(0.0, Math.min(1.0, cpuLoad));
  }

  private double getMemoryUsage() {
    final long usedMemory = memoryBean.getHeapMemoryUsage().getUsed();
    final long maxMemory = memoryBean.getHeapMemoryUsage().getMax();
    
    if (maxMemory <= 0) {
      return 0.0; // Unable to determine memory usage
    }
    
    return Math.max(0.0, Math.min(1.0, (double) usedMemory / maxMemory));
  }
}