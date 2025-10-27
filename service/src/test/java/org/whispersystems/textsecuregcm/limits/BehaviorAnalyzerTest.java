/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MutableClock;

class BehaviorAnalyzerTest {

  private FaultTolerantRedisClusterClient mockRedisClient;
  private ClusterLuaScript mockUpdateScript;
  private ClusterLuaScript mockGetScript;
  private ScheduledExecutorService mockScheduler;
  private MutableClock clock;
  private BehaviorAnalysisConfig config;
  private BehaviorAnalyzer behaviorAnalyzer;

  @BeforeEach
  void setUp() {
    mockRedisClient = mock(FaultTolerantRedisClusterClient.class);
    mockUpdateScript = mock(ClusterLuaScript.class);
    mockGetScript = mock(ClusterLuaScript.class);
    mockScheduler = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    config = BehaviorAnalysisConfig.defaultConfig();

    behaviorAnalyzer = new BehaviorAnalyzer(
        mockRedisClient,
        mockUpdateScript,
        mockGetScript,
        config,
        mockScheduler,
        clock
    );
  }

  @Test
  void testSchedulesPeriodicAnalysis() {
    verify(mockScheduler).scheduleAtFixedRate(
        any(Runnable.class),
        eq(config.analysisInterval().toSeconds()),
        eq(config.analysisInterval().toSeconds()),
        eq(TimeUnit.SECONDS)
    );
  }

  @Test
  void testRecordAction() {
    when(mockUpdateScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture("OK"));
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("5", "1", "1", "0")));

    final BehaviorEvent event = new BehaviorEvent(
        "user123",
        BehaviorAnalyzer.ActionType.MESSAGE,
        Instant.now(),
        "192.168.1.1",
        "TestAgent/1.0"
    );

    behaviorAnalyzer.recordAction(event).toCompletableFuture().join();

    verify(mockUpdateScript).executeAsync(anyList(), anyList());
  }

  @Test
  void testAnalyzeRiskWithLowRisk() {
    // Mock behavior data indicating low risk
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("5", "1", "1", "0")));

    final BehaviorRiskScore riskScore = behaviorAnalyzer.analyzeRisk("user123")
        .toCompletableFuture().join();

    assertTrue(riskScore.riskLevel() < config.mediumRiskThreshold());
  }

  @Test
  void testAnalyzeRiskWithHighRisk() {
    // Mock behavior data indicating high risk (many actions, multiple IPs, multiple agents)
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("150", "8", "5", "1")));

    final BehaviorRiskScore riskScore = behaviorAnalyzer.analyzeRisk("user123")
        .toCompletableFuture().join();

    assertTrue(riskScore.riskLevel() > config.mediumRiskThreshold());
  }

  @Test
  void testIsSuspicious() {
    // Mock high-risk behavior data
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("200", "10", "6", "1")));

    final boolean isSuspicious = behaviorAnalyzer.isSuspicious("user123")
        .toCompletableFuture().join();

    assertTrue(isSuspicious);
  }

  @Test
  void testGetBehaviorMultiplierForHighRisk() {
    // Mock high-risk behavior data
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("200", "10", "6", "1")));

    final double multiplier = behaviorAnalyzer.getBehaviorMultiplier("user123")
        .toCompletableFuture().join();

    assertEquals(config.highRiskMultiplier(), multiplier, 0.001);
  }

  @Test
  void testGetBehaviorMultiplierForLowRisk() {
    // Mock low-risk behavior data
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("3", "1", "1", "0")));

    final double multiplier = behaviorAnalyzer.getBehaviorMultiplier("user123")
        .toCompletableFuture().join();

    assertEquals(config.lowRiskMultiplier(), multiplier, 0.001);
  }

  @Test
  void testGetBehaviorMultiplierForMediumRisk() {
    // Mock medium-risk behavior data
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(List.of("75", "3", "2", "0")));

    final double multiplier = behaviorAnalyzer.getBehaviorMultiplier("user123")
        .toCompletableFuture().join();

    assertEquals(config.mediumRiskMultiplier(), multiplier, 0.001);
  }

  @Test
  void testBehaviorEventCreation() {
    final BehaviorEvent event = BehaviorEvent.create(
        "user123",
        BehaviorAnalyzer.ActionType.REGISTRATION,
        "192.168.1.1",
        "TestAgent/1.0"
    );

    assertEquals("user123", event.identifier());
    assertEquals(BehaviorAnalyzer.ActionType.REGISTRATION, event.actionType());
    assertEquals("192.168.1.1", event.ipAddress());
    assertEquals("TestAgent/1.0", event.userAgent());
  }

  @Test
  void testBehaviorPatternTracking() {
    final BehaviorPattern pattern = new BehaviorPattern(
        Instant.now(),
        1,
        BehaviorAnalyzer.ActionType.MESSAGE
    );

    final BehaviorPattern updatedPattern = pattern.withNewAction(
        Instant.now().plusSeconds(10),
        BehaviorAnalyzer.ActionType.ATTACHMENT_UPLOAD
    );

    assertEquals(2, updatedPattern.actionCount());
    assertEquals(BehaviorAnalyzer.ActionType.ATTACHMENT_UPLOAD, updatedPattern.lastActionType());
  }

  @Test
  void testConfigValidation() {
    final BehaviorAnalysisConfig validConfig = BehaviorAnalysisConfig.defaultConfig();
    
    assertTrue(validConfig.hasValidThresholds());
    assertTrue(validConfig.hasPositiveDurations());
  }

  @Test
  void testBehaviorRiskScoreUtilityMethods() {
    final BehaviorRiskScore highRisk = new BehaviorRiskScore(0.9, 100, 5, config.analysisWindow());
    final BehaviorRiskScore lowRisk = new BehaviorRiskScore(0.1, 10, 1, config.analysisWindow());

    assertTrue(highRisk.isHighRisk(0.8));
    assertFalse(lowRisk.isHighRisk(0.8));
    assertTrue(lowRisk.isLowRisk(0.2));
    assertFalse(highRisk.isLowRisk(0.2));
  }

  @Test
  void testNeutralBehaviorRiskScore() {
    final BehaviorRiskScore neutral = BehaviorRiskScore.neutral();
    
    assertEquals(0.5, neutral.riskLevel(), 0.001);
    assertEquals(0, neutral.actionCount());
    assertEquals(1, neutral.uniqueIpCount());
  }

  @Test
  void testEmptyBehaviorData() {
    final BehaviorData empty = BehaviorData.empty();
    
    assertEquals(0, empty.actionCount());
    assertEquals(0, empty.uniqueIpCount());
    assertEquals(0, empty.uniqueUserAgentCount());
    assertFalse(empty.hasUnusualTimePatterns());
  }
}