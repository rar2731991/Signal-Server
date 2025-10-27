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

class IpReputationServiceTest {

  private FaultTolerantRedisClusterClient mockRedisClient;
  private ClusterLuaScript mockUpdateScript;
  private ClusterLuaScript mockGetScript;
  private ScheduledExecutorService mockScheduler;
  private MutableClock clock;
  private IpReputationConfig config;
  private IpReputationService reputationService;

  @BeforeEach
  void setUp() {
    mockRedisClient = mock(FaultTolerantRedisClusterClient.class);
    mockUpdateScript = mock(ClusterLuaScript.class);
    mockGetScript = mock(ClusterLuaScript.class);
    mockScheduler = mock(ScheduledExecutorService.class);
    clock = new MutableClock(0);
    config = IpReputationConfig.defaultConfig();

    reputationService = new IpReputationService(
        mockRedisClient,
        mockUpdateScript,
        mockGetScript,
        config,
        mockScheduler,
        clock
    );
  }

  @Test
  void testSchedulesPeriodicCleanup() {
    verify(mockScheduler).scheduleAtFixedRate(
        any(Runnable.class),
        eq(config.cleanupInterval().toMinutes()),
        eq(config.cleanupInterval().toMinutes()),
        eq(TimeUnit.MINUTES)
    );
  }

  @Test
  void testRecordViolation() {
    when(mockUpdateScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(null));

    reputationService.recordViolation("192.168.1.1", 
        IpReputationService.ViolationType.RATE_LIMIT_EXCEEDED)
        .toCompletableFuture().join();

    verify(mockUpdateScript).executeAsync(anyList(), anyList());
  }

  @Test
  void testRecordGoodBehavior() {
    when(mockUpdateScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(null));

    reputationService.recordGoodBehavior("192.168.1.1")
        .toCompletableFuture().join();

    verify(mockUpdateScript).executeAsync(anyList(), anyList());
  }

  @Test
  void testGetReputationScore() {
    // Mock Redis response for reputation data
    final List<String> mockResponse = List.of("50.0", "1000000", "5");
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final IpReputationScore score = reputationService.getReputationScore("192.168.1.1")
        .toCompletableFuture().join();

    assertTrue(score.score() >= 0.0 && score.score() <= 1.0);
    assertEquals(5, score.violationCount());
  }

  @Test
  void testShouldApplyStrictLimits() {
    // Mock low reputation score
    final List<String> mockResponse = List.of("-50.0", "1000000", "10");
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final boolean shouldApplyStrict = reputationService.shouldApplyStrictLimits("192.168.1.1")
        .toCompletableFuture().join();

    assertTrue(shouldApplyStrict);
  }

  @Test
  void testGetRateLimitMultiplierForGoodReputation() {
    // Mock high reputation score
    final List<String> mockResponse = List.of("80.0", "1000000", "0");
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final double multiplier = reputationService.getRateLimitMultiplier("192.168.1.1")
        .toCompletableFuture().join();

    assertEquals(config.goodReputationMultiplier(), multiplier, 0.001);
  }

  @Test
  void testGetRateLimitMultiplierForBadReputation() {
    // Mock low reputation score
    final List<String> mockResponse = List.of("-80.0", "1000000", "15");
    when(mockGetScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final double multiplier = reputationService.getRateLimitMultiplier("192.168.1.1")
        .toCompletableFuture().join();

    assertEquals(config.badReputationMultiplier(), multiplier, 0.001);
  }

  @Test
  void testInvalidIpAddressHandling() {
    // Test with invalid IP address
    final IpReputationScore score = reputationService.getReputationScore("invalid-ip")
        .toCompletableFuture().join();

    assertEquals(IpReputationScore.neutral().score(), score.score(), 0.001);
  }

  @Test
  void testViolationTypeScoreImpacts() {
    assertEquals(-10.0, IpReputationService.ViolationType.RATE_LIMIT_EXCEEDED.getScoreImpact());
    assertEquals(-25.0, IpReputationService.ViolationType.BRUTE_FORCE_ATTEMPT.getScoreImpact());
    assertEquals(-20.0, IpReputationService.ViolationType.SPAM_DETECTED.getScoreImpact());
  }

  @Test
  void testConfigValidation() {
    final IpReputationConfig validConfig = IpReputationConfig.defaultConfig();
    
    assertTrue(validConfig.hasValidScoreRange());
    assertTrue(validConfig.hasValidThresholds());
    assertTrue(validConfig.hasPositiveDurations());
  }

  @Test
  void testReputationScoreUtilityMethods() {
    final IpReputationScore highScore = new IpReputationScore(0.8, 2, Instant.now());
    final IpReputationScore lowScore = new IpReputationScore(0.2, 10, Instant.now());

    assertTrue(highScore.isGoodReputation(0.7));
    assertFalse(lowScore.isGoodReputation(0.7));
    assertTrue(lowScore.isBadReputation(0.3));
    assertFalse(highScore.isBadReputation(0.3));
  }

  @Test
  void testNeutralReputationScore() {
    final IpReputationScore neutral = IpReputationScore.neutral();
    
    assertEquals(0.5, neutral.score(), 0.001);
    assertEquals(0, neutral.violationCount());
  }
}