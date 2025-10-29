/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Default implementation of SystemMetrics that uses JVM and Micrometer metrics.
 */
public class DefaultSystemMetrics implements SystemMetrics {
  
  private final OperatingSystemMXBean osBean;
  private final MemoryMXBean memoryBean;
  private final MeterRegistry meterRegistry;
  private final AtomicLong activeConnections;
  private final AtomicReference<Double> currentRequestRate;
  private final AtomicReference<Double> averageResponseTime;
  private final AtomicReference<Double> errorRate;
  
  public DefaultSystemMetrics() {
    this(Metrics.globalRegistry);
  }
  
  public DefaultSystemMetrics(final MeterRegistry meterRegistry) {
    this.osBean = ManagementFactory.getOperatingSystemMXBean();
    this.memoryBean = ManagementFactory.getMemoryMXBean();
    this.meterRegistry = meterRegistry;
    this.activeConnections = new AtomicLong(0);
    this.currentRequestRate = new AtomicReference<>(0.0);
    this.averageResponseTime = new AtomicReference<>(0.0);
    this.errorRate = new AtomicReference<>(0.0);
    
    // Register gauges for metrics
    Gauge.builder("system.cpu.utilization", this, DefaultSystemMetrics::getCpuUtilization)
        .register(meterRegistry);
    Gauge.builder("system.memory.utilization", this, DefaultSystemMetrics::getMemoryUtilization)
        .register(meterRegistry);
    Gauge.builder("system.connections.active", this, obj -> (double) obj.getActiveConnections())
        .register(meterRegistry);
  }

  @Override
  public double getCpuUtilization() {
    // Try to get system CPU load, fallback to process CPU load
    if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOsBean) {
      final double systemLoad = sunOsBean.getSystemCpuLoad();
      if (systemLoad >= 0) {
        return systemLoad;
      }
      return sunOsBean.getProcessCpuLoad();
    }
    
    // Fallback to system load average if available
    final double loadAverage = osBean.getSystemLoadAverage();
    if (loadAverage >= 0) {
      final int processors = osBean.getAvailableProcessors();
      return Math.min(1.0, loadAverage / processors);
    }
    
    return 0.0; // Unable to determine CPU utilization
  }

  @Override
  public double getMemoryUtilization() {
    final long used = memoryBean.getHeapMemoryUsage().getUsed();
    final long max = memoryBean.getHeapMemoryUsage().getMax();
    
    if (max <= 0) {
      return 0.0;
    }
    
    return (double) used / max;
  }

  @Override
  public long getActiveConnections() {
    return activeConnections.get();
  }

  @Override
  public double getCurrentRequestRate() {
    return currentRequestRate.get();
  }

  @Override
  public double getAverageResponseTime() {
    return averageResponseTime.get();
  }

  @Override
  public double getErrorRate() {
    return errorRate.get();
  }
  
  // Methods to update metrics (called by the application)
  public void incrementActiveConnections() {
    activeConnections.incrementAndGet();
  }
  
  public void decrementActiveConnections() {
    activeConnections.decrementAndGet();
  }
  
  public void updateRequestRate(final double rate) {
    currentRequestRate.set(rate);
  }
  
  public void updateAverageResponseTime(final double responseTime) {
    averageResponseTime.set(responseTime);
  }
  
  public void updateErrorRate(final double rate) {
    errorRate.set(rate);
  }
}