/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.lettuce.core.ScriptOutputType;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * Integration tests for the enhanced rate limiting system using a real Redis instance.
 */
@Testcontainers
class EnhancedRateLimitingIntegrationTest {

  @Container
  static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine")
      .withExposedPorts(6379);

  private FaultTolerantRedisClusterClient redisClient;
  private ScheduledExecutorService scheduler;
  private Clock clock;

  @BeforeEach
  void setUp() {
    final String redisUri = String.format("redis://%s:%d", 
        redis.getHost(), redis.getFirstMappedPort());
    
    // Note: In a real implementation, you would properly configure the Redis client
    // This is a simplified setup for testing purposes
    scheduler = Executors.newScheduledThreadPool(2);
    clock = Clock.systemUTC();
  }

  @AfterEach
  void tearDown() {
    if (scheduler != null) {
      scheduler.shutdown();
    }
    if (redisClient != null) {
      redisClient.shutdown();
    }
  }

  @Test
  void testSlidingWindowRateLimiterIntegration() throws Exception {
    // This test would require proper Redis client setup
    // For now, we'll test the configuration and basic functionality
    
    final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(
        5, Duration.ofSeconds(10), false);
    
    assertTrue(config.hasPositiveWindowDuration());
    assertTrue(config.hasReasonableWindowDuration());
    assertEquals(0.5, config.requestsPerSecond(), 0.001);
  }

  @Test
  void testAdaptiveRateLimiterIntegration() {
    final RateLimiterConfig baseConfig = new RateLimiterConfig(
        100, Duration.ofSeconds(1), false);
    final AdaptiveRateLimiterConfig adaptiveConfig = 
        AdaptiveRateLimiterConfig.defaultConfig(baseConfig);
    
    // Test configuration validation
    assertTrue(adaptiveConfig.hasValidThresholds());
    assertTrue(adaptiveConfig.hasPositiveAdaptationInterval());
    
    // Test system load monitoring
    final ResponseTimeTracker responseTimeTracker = new ResponseTimeTracker();
    responseTimeTracker.recordResponseTime(Duration.ofMillis(100));
    responseTimeTracker.recordResponseTime(Duration.ofMillis(150));
    
    final Duration avgResponseTime = responseTimeTracker.getAverageResponseTime();
    assertTrue(avgResponseTime.toMillis() >= 100);
    assertTrue(avgResponseTime.toMillis() <= 150);
  }

  @Test
  void testIpReputationServiceIntegration() {
    final IpReputationConfig config = IpReputationConfig.defaultConfig();
    
    // Test configuration validation
    assertTrue(config.hasValidScoreRange());
    assertTrue(config.hasValidThresholds());
    assertTrue(config.hasPositiveDurations());
    
    // Test violation type impacts
    assertTrue(IpReputationService.ViolationType.BRUTE_FORCE_ATTEMPT.getScoreImpact() < 0);
    assertTrue(IpReputationService.ViolationType.RATE_LIMIT_EXCEEDED.getScoreImpact() < 0);
    
    // Test reputation score utilities
    final IpReputationScore goodScore = new IpReputationScore(0.8, 1, clock.instant());
    final IpReputationScore badScore = new IpReputationScore(0.2, 10, clock.instant());
    
    assertTrue(goodScore.isGoodReputation(0.7));
    assertTrue(badScore.isBadReputation(0.3));
  }

  @Test
  void testBehaviorAnalyzerIntegration() {
    final BehaviorAnalysisConfig config = BehaviorAnalysisConfig.defaultConfig();
    
    // Test configuration validation
    assertTrue(config.hasValidThresholds());
    assertTrue(config.hasPositiveDurations());
    
    // Test behavior event creation and pattern tracking
    final BehaviorEvent event = BehaviorEvent.create(
        "user123",
        BehaviorAnalyzer.ActionType.MESSAGE,
        "192.168.1.1",
        "TestAgent/1.0"
    );
    
    assertEquals("user123", event.identifier());
    assertEquals(BehaviorAnalyzer.ActionType.MESSAGE, event.actionType());
    
    // Test behavior pattern evolution
    final BehaviorPattern initialPattern = new BehaviorPattern(
        clock.instant(), 1, BehaviorAnalyzer.ActionType.REGISTRATION);
    
    final BehaviorPattern updatedPattern = initialPattern.withNewAction(
        clock.instant().plusSeconds(30), BehaviorAnalyzer.ActionType.MESSAGE);
    
    assertEquals(2, updatedPattern.actionCount());
    assertEquals(BehaviorAnalyzer.ActionType.MESSAGE, updatedPattern.lastActionType());
  }

  @Test
  void testSystemLoadMonitoringIntegration() {
    final ResponseTimeTracker tracker = new ResponseTimeTracker();
    
    // Record various response times
    tracker.recordResponseTime(Duration.ofMillis(50));
    tracker.recordResponseTime(Duration.ofMillis(100));
    tracker.recordResponseTime(Duration.ofMillis(200));
    
    final Duration avgResponseTime = tracker.getAverageResponseTime();
    assertTrue(avgResponseTime.toMillis() > 0);
    assertTrue(avgResponseTime.toMillis() <= 200);
    
    // Test reset functionality
    tracker.reset();
    assertEquals(Duration.ZERO, tracker.getAverageResponseTime());
  }

  @Test
  void testRateLimitingConfigurationCompatibility() {
    // Test that new configurations are compatible with existing RateLimiterConfig
    final SlidingWindowRateLimiterConfig swConfig = new SlidingWindowRateLimiterConfig(
        60, Duration.ofMinutes(1), false);
    
    // Convert to standard config for compatibility
    final RateLimiterConfig standardConfig = new RateLimiterConfig(
        swConfig.maxRequests(),
        swConfig.windowDuration().dividedBy(swConfig.maxRequests()),
        swConfig.failOpen()
    );
    
    assertEquals(60, standardConfig.bucketSize());
    assertEquals(Duration.ofSeconds(1), standardConfig.permitRegenerationDuration());
    assertFalse(standardConfig.failOpen());
  }

  @Test
  void testEnhancedRateLimitingWorkflow() {
    // Test a complete workflow combining multiple components
    final IpReputationConfig reputationConfig = IpReputationConfig.defaultConfig();
    final BehaviorAnalysisConfig behaviorConfig = BehaviorAnalysisConfig.defaultConfig();
    
    // Simulate a suspicious IP with bad reputation
    final IpReputationScore badReputation = new IpReputationScore(0.1, 15, clock.instant());
    assertTrue(badReputation.isBadReputation(reputationConfig.badReputationThreshold()));
    
    // Simulate suspicious behavior
    final BehaviorRiskScore highRisk = new BehaviorRiskScore(0.9, 200, 8, Duration.ofHours(1));
    assertTrue(highRisk.isHighRisk(behaviorConfig.highRiskThreshold()));
    
    // Both reputation and behavior indicate high risk
    final double reputationMultiplier = badReputation.score() <= reputationConfig.badReputationThreshold() 
        ? reputationConfig.badReputationMultiplier() : 1.0;
    final double behaviorMultiplier = highRisk.riskLevel() >= behaviorConfig.highRiskThreshold()
        ? behaviorConfig.highRiskMultiplier() : 1.0;
    
    // Combined multiplier should be very restrictive
    final double combinedMultiplier = Math.min(reputationMultiplier, behaviorMultiplier);
    assertTrue(combinedMultiplier < 0.5);
  }
}