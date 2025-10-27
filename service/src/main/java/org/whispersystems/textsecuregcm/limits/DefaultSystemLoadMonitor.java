/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;

/**
 * Default implementation of SystemLoadMonitor that combines multiple system metrics
 * to provide a comprehensive view of system load for adaptive rate limiting.
 */
public class DefaultSystemLoadMonitor implements AdaptiveRateLimiter.SystemLoadMonitor {

  private static final Logger logger = LoggerFactory.getLogger(DefaultSystemLoadMonitor.class);

  private final OperatingSystemMXBean osBean;
  private final MemoryMXBean memoryBean;
  private final Clock clock;
  private final AtomicReference<LoadSnapshot> lastSnapshot;
  
  // Configuration
  private static final Duration CACHE_DURATION = Duration.ofSeconds(5); // Cache load calculation for 5 seconds
  private static final double CPU_WEIGHT = 0.4;
  private static final double MEMORY_WEIGHT = 0.3;
  private static final double LOAD_AVERAGE_WEIGHT = 0.3;

  public DefaultSystemLoadMonitor(final Clock clock) {
    this.clock = clock;
    this.osBean = ManagementFactory.getOperatingSystemMXBean();
    this.memoryBean = ManagementFactory.getMemoryMXBean();
    this.lastSnapshot = new AtomicReference<>();
    
    // Register metrics
    Gauge.builder(MetricsUtil.name(getClass(), "systemLoad"))
        .description("Current system load as calculated by DefaultSystemLoadMonitor")
        .register(Metrics.globalRegistry, this, DefaultSystemLoadMonitor::getCurrentLoad);
    
    Gauge.builder(MetricsUtil.name(getClass(), "cpuLoad"))
        .description("Current CPU load")
        .register(Metrics.globalRegistry, this, DefaultSystemLoadMonitor::getCpuLoad);
    
    Gauge.builder(MetricsUtil.name(getClass(), "memoryLoad"))
        .description("Current memory load")
        .register(Metrics.globalRegistry, this, DefaultSystemLoadMonitor::getMemoryLoad);
  }

  @Override
  public double getCurrentLoad() {
    final Instant now = clock.instant();
    final LoadSnapshot cached = lastSnapshot.get();
    
    // Use cached value if recent enough
    if (cached != null && Duration.between(cached.timestamp, now).compareTo(CACHE_DURATION) < 0) {
      return cached.load;
    }
    
    // Calculate new load
    final double newLoad = calculateSystemLoad();
    lastSnapshot.set(new LoadSnapshot(now, newLoad));
    
    return newLoad;
  }

  /**
   * Gets the current CPU load component.
   * 
   * @return CPU load between 0.0 and 1.0
   */
  public double getCpuLoad() {
    try {
      // Process CPU load (recent CPU usage by the JVM process)
      final double processCpuLoad = osBean.getProcessCpuLoad();
      
      // System CPU load (recent CPU usage for the whole system)
      final double systemCpuLoad = osBean.getSystemCpuLoad();
      
      // Use the higher of the two, but prefer process CPU load if available
      if (processCpuLoad >= 0.0) {
        return Math.max(processCpuLoad, systemCpuLoad >= 0.0 ? systemCpuLoad : 0.0);
      } else if (systemCpuLoad >= 0.0) {
        return systemCpuLoad;
      } else {
        // Fallback to load average if CPU load is not available
        final double loadAverage = osBean.getSystemLoadAverage();
        if (loadAverage >= 0.0) {
          final int availableProcessors = osBean.getAvailableProcessors();
          return Math.min(1.0, loadAverage / availableProcessors);
        }
        return 0.0;
      }
    } catch (final Exception e) {
      logger.warn("Failed to get CPU load", e);
      return 0.0;
    }
  }

  /**
   * Gets the current memory load component.
   * 
   * @return memory load between 0.0 and 1.0
   */
  public double getMemoryLoad() {
    try {
      final long usedMemory = memoryBean.getHeapMemoryUsage().getUsed();
      final long maxMemory = memoryBean.getHeapMemoryUsage().getMax();
      
      if (maxMemory > 0) {
        return Math.min(1.0, (double) usedMemory / maxMemory);
      }
      return 0.0;
    } catch (final Exception e) {
      logger.warn("Failed to get memory load", e);
      return 0.0;
    }
  }

  /**
   * Gets the current load average component.
   * 
   * @return load average normalized between 0.0 and 1.0
   */
  public double getLoadAverageLoad() {
    try {
      final double loadAverage = osBean.getSystemLoadAverage();
      if (loadAverage >= 0.0) {
        final int availableProcessors = osBean.getAvailableProcessors();
        return Math.min(1.0, loadAverage / availableProcessors);
      }
      return 0.0;
    } catch (final Exception e) {
      logger.warn("Failed to get load average", e);
      return 0.0;
    }
  }

  /**
   * Calculates the overall system load by combining multiple metrics.
   * 
   * @return combined system load between 0.0 and 1.0
   */
  private double calculateSystemLoad() {
    final double cpuLoad = getCpuLoad();
    final double memoryLoad = getMemoryLoad();
    final double loadAverageLoad = getLoadAverageLoad();
    
    // Weighted combination of different load metrics
    final double combinedLoad = (cpuLoad * CPU_WEIGHT) + 
                               (memoryLoad * MEMORY_WEIGHT) + 
                               (loadAverageLoad * LOAD_AVERAGE_WEIGHT);
    
    // Ensure result is within bounds
    final double normalizedLoad = Math.max(0.0, Math.min(1.0, combinedLoad));
    
    logger.debug("System load calculated: CPU={}, Memory={}, LoadAvg={}, Combined={}", 
        cpuLoad, memoryLoad, loadAverageLoad, normalizedLoad);
    
    return normalizedLoad;
  }

  /**
   * Snapshot of load calculation at a specific time.
   */
  private static class LoadSnapshot {
    final Instant timestamp;
    final double load;

    LoadSnapshot(final Instant timestamp, final double load) {
      this.timestamp = timestamp;
      this.load = load;
    }
  }
}