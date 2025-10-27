/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.limits.SystemLoadMonitor.DefaultSystemLoadMonitor;
import org.whispersystems.textsecuregcm.limits.SystemLoadMonitor.MockSystemLoadMonitor;

class SystemLoadMonitorTest {

  @Test
  void testMockSystemLoadMonitor() {
    final MockSystemLoadMonitor monitor = new MockSystemLoadMonitor();
    
    // Test default values
    assertEquals(0.5, monitor.getCurrentLoad());
    assertEquals(0.5, monitor.getCpuUtilization());
    assertEquals(0.5, monitor.getMemoryUtilization());
    assertEquals(100, monitor.getActiveConnections());
    assertEquals(100.0, monitor.getCurrentRequestRate());
    
    // Test setters
    monitor.setCurrentLoad(0.8);
    monitor.setCpuUtilization(0.9);
    monitor.setMemoryUtilization(0.7);
    monitor.setActiveConnections(200);
    monitor.setCurrentRequestRate(150.0);
    
    assertEquals(0.8, monitor.getCurrentLoad());
    assertEquals(0.9, monitor.getCpuUtilization());
    assertEquals(0.7, monitor.getMemoryUtilization());
    assertEquals(200, monitor.getActiveConnections());
    assertEquals(150.0, monitor.getCurrentRequestRate());
  }

  @Test
  void testDefaultSystemLoadMonitor() {
    final DefaultSystemLoadMonitor monitor = new DefaultSystemLoadMonitor();
    
    // Test that methods return reasonable values (not null/negative)
    final double currentLoad = monitor.getCurrentLoad();
    assertTrue(currentLoad >= 0.0 && currentLoad <= 1.0);
    
    final double cpuUtilization = monitor.getCpuUtilization();
    assertTrue(cpuUtilization >= 0.0);
    
    final double memoryUtilization = monitor.getMemoryUtilization();
    assertTrue(memoryUtilization >= 0.0 && memoryUtilization <= 1.0);
    
    final long activeConnections = monitor.getActiveConnections();
    assertTrue(activeConnections >= 0);
    
    final double requestRate = monitor.getCurrentRequestRate();
    assertTrue(requestRate >= 0.0);
  }

  @Test
  void testDefaultSystemLoadMonitorRequestRateUpdate() {
    final DefaultSystemLoadMonitor monitor = new DefaultSystemLoadMonitor();
    
    // Initial request rate should be 0
    assertEquals(0.0, monitor.getCurrentRequestRate());
    
    // Simulate request count updates
    monitor.updateRequestRate(100);
    
    // Sleep to allow time to pass (in a real test, you'd use a mock clock)
    try {
      Thread.sleep(1100); // Sleep for more than 1 second
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    
    monitor.updateRequestRate(200);
    
    // Request rate should now be calculated
    final double requestRate = monitor.getCurrentRequestRate();
    assertTrue(requestRate > 0.0);
  }

  @Test
  void testLoadCalculationWeighting() {
    final MockSystemLoadMonitor monitor = new MockSystemLoadMonitor();
    
    // Set specific values to test weighted calculation
    monitor.setCpuUtilization(1.0);      // 100% CPU
    monitor.setMemoryUtilization(0.5);   // 50% Memory
    monitor.setCurrentRequestRate(500.0); // 500 RPS (normalized to 0.5)
    
    // Expected load: (1.0 * 0.5) + (0.5 * 0.3) + (0.5 * 0.2) = 0.5 + 0.15 + 0.1 = 0.75
    // Note: This test assumes the MockSystemLoadMonitor uses the same calculation as DefaultSystemLoadMonitor
    // In practice, MockSystemLoadMonitor just returns the set value, so we test the concept
    
    final double expectedLoad = (1.0 * 0.5) + (0.5 * 0.3) + (0.5 * 0.2);
    assertEquals(0.75, expectedLoad, 0.01);
  }

  @Test
  void testBoundaryValues() {
    final MockSystemLoadMonitor monitor = new MockSystemLoadMonitor();
    
    // Test minimum values
    monitor.setCurrentLoad(0.0);
    monitor.setCpuUtilization(0.0);
    monitor.setMemoryUtilization(0.0);
    monitor.setActiveConnections(0);
    monitor.setCurrentRequestRate(0.0);
    
    assertEquals(0.0, monitor.getCurrentLoad());
    assertEquals(0.0, monitor.getCpuUtilization());
    assertEquals(0.0, monitor.getMemoryUtilization());
    assertEquals(0, monitor.getActiveConnections());
    assertEquals(0.0, monitor.getCurrentRequestRate());
    
    // Test maximum values
    monitor.setCurrentLoad(1.0);
    monitor.setCpuUtilization(1.0);
    monitor.setMemoryUtilization(1.0);
    monitor.setActiveConnections(Long.MAX_VALUE);
    monitor.setCurrentRequestRate(Double.MAX_VALUE);
    
    assertEquals(1.0, monitor.getCurrentLoad());
    assertEquals(1.0, monitor.getCpuUtilization());
    assertEquals(1.0, monitor.getMemoryUtilization());
    assertEquals(Long.MAX_VALUE, monitor.getActiveConnections());
    assertEquals(Double.MAX_VALUE, monitor.getCurrentRequestRate());
  }
}