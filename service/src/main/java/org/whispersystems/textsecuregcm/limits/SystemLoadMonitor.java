/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

/**
 * Interface for monitoring system load metrics to enable adaptive rate limiting.
 */
public interface SystemLoadMonitor {

  /**
   * Gets the current system load as a value between 0.0 and 1.0.
   * 
   * @return Current system load (0.0 = no load, 1.0 = maximum load)
   */
  double getCurrentLoad();

  /**
   * Gets the current CPU utilization as a percentage.
   * 
   * @return CPU utilization (0.0 to 1.0)
   */
  double getCpuUtilization();

  /**
   * Gets the current memory utilization as a percentage.
   * 
   * @return Memory utilization (0.0 to 1.0)
   */
  double getMemoryUtilization();

  /**
   * Gets the current number of active connections.
   * 
   * @return Number of active connections
   */
  long getActiveConnections();

  /**
   * Gets the current request rate (requests per second).
   * 
   * @return Current request rate
   */
  double getCurrentRequestRate();

  /**
   * Default implementation that provides basic system metrics.
   */
  class DefaultSystemLoadMonitor implements SystemLoadMonitor {
    
    private final java.lang.management.OperatingSystemMXBean osBean;
    private final java.lang.management.MemoryMXBean memoryBean;
    private volatile long lastRequestCount = 0;
    private volatile long lastRequestTime = System.currentTimeMillis();
    private volatile double currentRequestRate = 0.0;

    public DefaultSystemLoadMonitor() {
      this.osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
      this.memoryBean = java.lang.management.ManagementFactory.getMemoryMXBean();
    }

    @Override
    public double getCurrentLoad() {
      // Combine CPU, memory, and request rate into overall load metric
      final double cpuLoad = getCpuUtilization();
      final double memoryLoad = getMemoryUtilization();
      final double requestLoad = Math.min(1.0, getCurrentRequestRate() / 1000.0); // Normalize to 1000 RPS
      
      // Weighted average: CPU 50%, Memory 30%, Request Rate 20%
      return (cpuLoad * 0.5) + (memoryLoad * 0.3) + (requestLoad * 0.2);
    }

    @Override
    public double getCpuUtilization() {
      final double systemLoadAverage = osBean.getSystemLoadAverage();
      final int availableProcessors = osBean.getAvailableProcessors();
      
      if (systemLoadAverage < 0) {
        return 0.0; // Load average not available
      }
      
      // Normalize load average by number of processors
      return Math.min(1.0, systemLoadAverage / availableProcessors);
    }

    @Override
    public double getMemoryUtilization() {
      final java.lang.management.MemoryUsage heapMemoryUsage = memoryBean.getHeapMemoryUsage();
      final long used = heapMemoryUsage.getUsed();
      final long max = heapMemoryUsage.getMax();
      
      if (max <= 0) {
        return 0.0;
      }
      
      return (double) used / max;
    }

    @Override
    public long getActiveConnections() {
      // This would typically be provided by the application server
      // For now, return a placeholder value
      return 0;
    }

    @Override
    public double getCurrentRequestRate() {
      // This would typically be updated by request interceptors
      // For now, return the cached value
      return currentRequestRate;
    }

    /**
     * Updates the request rate calculation (should be called by request interceptors).
     */
    public void updateRequestRate(long currentRequestCount) {
      final long currentTime = System.currentTimeMillis();
      final long timeDelta = currentTime - lastRequestTime;
      
      if (timeDelta > 1000) { // Update every second
        final long requestDelta = currentRequestCount - lastRequestCount;
        currentRequestRate = (double) requestDelta / (timeDelta / 1000.0);
        
        lastRequestCount = currentRequestCount;
        lastRequestTime = currentTime;
      }
    }
  }

  /**
   * Mock implementation for testing.
   */
  class MockSystemLoadMonitor implements SystemLoadMonitor {
    private volatile double currentLoad = 0.5;
    private volatile double cpuUtilization = 0.5;
    private volatile double memoryUtilization = 0.5;
    private volatile long activeConnections = 100;
    private volatile double currentRequestRate = 100.0;

    @Override
    public double getCurrentLoad() {
      return currentLoad;
    }

    @Override
    public double getCpuUtilization() {
      return cpuUtilization;
    }

    @Override
    public double getMemoryUtilization() {
      return memoryUtilization;
    }

    @Override
    public long getActiveConnections() {
      return activeConnections;
    }

    @Override
    public double getCurrentRequestRate() {
      return currentRequestRate;
    }

    // Setters for testing
    public void setCurrentLoad(double load) { this.currentLoad = load; }
    public void setCpuUtilization(double cpu) { this.cpuUtilization = cpu; }
    public void setMemoryUtilization(double memory) { this.memoryUtilization = memory; }
    public void setActiveConnections(long connections) { this.activeConnections = connections; }
    public void setCurrentRequestRate(double rate) { this.currentRequestRate = rate; }
  }
}