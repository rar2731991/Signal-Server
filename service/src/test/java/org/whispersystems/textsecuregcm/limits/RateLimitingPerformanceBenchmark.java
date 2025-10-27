/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Performance benchmarks for the enhanced rate limiting system.
 * These tests measure throughput, latency, and resource usage.
 */
class RateLimitingPerformanceBenchmark {

  private static final Logger logger = LoggerFactory.getLogger(RateLimitingPerformanceBenchmark.class);

  private ExecutorService executorService;
  private Clock clock;

  @BeforeEach
  void setUp() {
    executorService = Executors.newFixedThreadPool(10);
    clock = Clock.systemUTC();
  }

  @AfterEach
  void tearDown() {
    if (executorService != null) {
      executorService.shutdown();
      try {
        if (!executorService.awaitTermination(5, TimeUnit.SECONDS)) {
          executorService.shutdownNow();
        }
      } catch (InterruptedException e) {
        executorService.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
  }

  @Test
  void benchmarkResponseTimeTracker() {
    final ResponseTimeTracker tracker = new ResponseTimeTracker();
    final int iterations = 100_000;
    
    final long startTime = System.nanoTime();
    
    for (int i = 0; i < iterations; i++) {
      tracker.recordResponseTime(Duration.ofMillis(100 + (i % 50)));
    }
    
    final long endTime = System.nanoTime();
    final long durationMs = (endTime - startTime) / 1_000_000;
    
    logger.info("ResponseTimeTracker benchmark: {} operations in {}ms ({} ops/sec)",
        iterations, durationMs, (iterations * 1000L) / Math.max(durationMs, 1));
    
    // Verify functionality still works
    final Duration avgResponseTime = tracker.getAverageResponseTime();
    assertTrue(avgResponseTime.toMillis() > 0);
    assertTrue(avgResponseTime.toMillis() < 200);
  }

  @Test
  void benchmarkBehaviorPatternTracking() {
    final int iterations = 50_000;
    final List<BehaviorPattern> patterns = new ArrayList<>();
    
    final long startTime = System.nanoTime();
    
    BehaviorPattern pattern = new BehaviorPattern(
        clock.instant(), 1, BehaviorAnalyzer.ActionType.REGISTRATION);
    
    for (int i = 0; i < iterations; i++) {
      pattern = pattern.withNewAction(
          clock.instant().plusSeconds(i),
          BehaviorAnalyzer.ActionType.values()[i % BehaviorAnalyzer.ActionType.values().length]
      );
      
      if (i % 1000 == 0) {
        patterns.add(pattern);
      }
    }
    
    final long endTime = System.nanoTime();
    final long durationMs = (endTime - startTime) / 1_000_000;
    
    logger.info("BehaviorPattern benchmark: {} operations in {}ms ({} ops/sec)",
        iterations, durationMs, (iterations * 1000L) / Math.max(durationMs, 1));
    
    // Verify final pattern
    assertEquals(iterations, pattern.actionCount());
    assertFalse(patterns.isEmpty());
  }

  @Test
  void benchmarkIpReputationScoreCalculation() {
    final IpReputationConfig config = IpReputationConfig.defaultConfig();
    final int iterations = 100_000;
    
    final long startTime = System.nanoTime();
    
    for (int i = 0; i < iterations; i++) {
      final IpReputationScore score = new IpReputationScore(
          0.5 + (i % 100) / 200.0,  // Score between 0.5 and 1.0
          i % 20,                   // Violation count
          clock.instant()
      );
      
      // Perform typical operations
      score.isGoodReputation(config.goodReputationThreshold());
      score.isBadReputation(config.badReputationThreshold());
    }
    
    final long endTime = System.nanoTime();
    final long durationMs = (endTime - startTime) / 1_000_000;
    
    logger.info("IpReputationScore benchmark: {} operations in {}ms ({} ops/sec)",
        iterations, durationMs, (iterations * 1000L) / Math.max(durationMs, 1));
  }

  @Test
  void benchmarkBehaviorRiskScoreCalculation() {
    final BehaviorAnalysisConfig config = BehaviorAnalysisConfig.defaultConfig();
    final int iterations = 100_000;
    
    final long startTime = System.nanoTime();
    
    for (int i = 0; i < iterations; i++) {
      final BehaviorRiskScore riskScore = new BehaviorRiskScore(
          (i % 100) / 100.0,       // Risk level between 0.0 and 1.0
          i % 1000,                // Action count
          (i % 10) + 1,            // Unique IP count
          Duration.ofHours(1)
      );
      
      // Perform typical operations
      riskScore.isHighRisk(config.highRiskThreshold());
      riskScore.isLowRisk(config.lowRiskThreshold());
    }
    
    final long endTime = System.nanoTime();
    final long durationMs = (endTime - startTime) / 1_000_000;
    
    logger.info("BehaviorRiskScore benchmark: {} operations in {}ms ({} ops/sec)",
        iterations, durationMs, (iterations * 1000L) / Math.max(durationMs, 1));
  }

  @Test
  void benchmarkConcurrentRateLimitingOperations() throws InterruptedException {
    final int threadCount = 10;
    final int operationsPerThread = 10_000;
    final AtomicLong successCount = new AtomicLong(0);
    final AtomicLong errorCount = new AtomicLong(0);
    
    final List<CompletableFuture<Void>> futures = new ArrayList<>();
    final long startTime = System.nanoTime();
    
    for (int t = 0; t < threadCount; t++) {
      final int threadId = t;
      final CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
        for (int i = 0; i < operationsPerThread; i++) {
          try {
            // Simulate rate limiting operations
            final String key = "thread-" + threadId + "-op-" + i;
            
            // Create various rate limiting objects
            final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(
                100, Duration.ofMinutes(1), false);
            
            final IpReputationScore score = new IpReputationScore(
                0.5 + (i % 50) / 100.0, i % 10, clock.instant());
            
            final BehaviorRiskScore riskScore = new BehaviorRiskScore(
                (i % 100) / 100.0, i, (i % 5) + 1, Duration.ofHours(1));
            
            // Perform calculations
            config.requestsPerSecond();
            score.isGoodReputation(0.7);
            riskScore.isHighRisk(0.8);
            
            successCount.incrementAndGet();
          } catch (Exception e) {
            errorCount.incrementAndGet();
          }
        }
      }, executorService);
      
      futures.add(future);
    }
    
    // Wait for all operations to complete
    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    
    final long endTime = System.nanoTime();
    final long durationMs = (endTime - startTime) / 1_000_000;
    final long totalOperations = threadCount * operationsPerThread;
    
    logger.info("Concurrent operations benchmark: {} operations in {}ms ({} ops/sec)",
        totalOperations, durationMs, (totalOperations * 1000L) / Math.max(durationMs, 1));
    logger.info("Success: {}, Errors: {}", successCount.get(), errorCount.get());
    
    // Verify most operations succeeded
    assertTrue(successCount.get() > totalOperations * 0.95);
    assertTrue(errorCount.get() < totalOperations * 0.05);
  }

  @Test
  void benchmarkMemoryUsage() {
    final Runtime runtime = Runtime.getRuntime();
    final long initialMemory = runtime.totalMemory() - runtime.freeMemory();
    
    // Create many rate limiting objects to test memory usage
    final List<Object> objects = new ArrayList<>();
    final int objectCount = 10_000;
    
    for (int i = 0; i < objectCount; i++) {
      objects.add(new SlidingWindowRateLimiterConfig(100, Duration.ofMinutes(1), false));
      objects.add(new IpReputationScore(0.5, i, clock.instant()));
      objects.add(new BehaviorRiskScore(0.5, i, 1, Duration.ofHours(1)));
      objects.add(new BehaviorEvent("user" + i, BehaviorAnalyzer.ActionType.MESSAGE, 
          clock.instant(), "192.168.1." + (i % 255), "Agent/1.0"));
    }
    
    final long finalMemory = runtime.totalMemory() - runtime.freeMemory();
    final long memoryUsed = finalMemory - initialMemory;
    final double memoryPerObject = (double) memoryUsed / (objectCount * 4); // 4 objects per iteration
    
    logger.info("Memory usage benchmark: {} objects used {} bytes ({} bytes per object)",
        objectCount * 4, memoryUsed, memoryPerObject);
    
    // Verify reasonable memory usage (less than 1KB per object on average)
    assertTrue(memoryPerObject < 1024, 
        "Memory usage per object too high: " + memoryPerObject + " bytes");
    
    // Keep reference to prevent GC
    assertFalse(objects.isEmpty());
  }

  private void assertEquals(int expected, int actual) {
    if (expected != actual) {
      throw new AssertionError("Expected " + expected + " but was " + actual);
    }
  }

  private void assertFalse(boolean condition) {
    if (condition) {
      throw new AssertionError("Expected false but was true");
    }
  }
}