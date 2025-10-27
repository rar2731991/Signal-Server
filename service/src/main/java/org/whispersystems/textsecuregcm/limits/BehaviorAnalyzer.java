/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * Analyzes user behavior patterns to detect suspicious activities and inform rate limiting decisions.
 * Tracks various behavioral metrics and provides risk scoring for users and IP addresses.
 */
public class BehaviorAnalyzer {

  private static final Logger logger = LoggerFactory.getLogger(BehaviorAnalyzer.class);

  private final FaultTolerantRedisClusterClient redisClient;
  private final ClusterLuaScript updateBehaviorScript;
  private final ClusterLuaScript getBehaviorScript;
  private final BehaviorAnalysisConfig config;
  private final Clock clock;
  private final Map<String, BehaviorPattern> recentPatterns;
  private final Counter suspiciousActivityCounter;
  private final Counter behaviorAnalysisCounter;

  public BehaviorAnalyzer(
      final FaultTolerantRedisClusterClient redisClient,
      final ClusterLuaScript updateBehaviorScript,
      final ClusterLuaScript getBehaviorScript,
      final BehaviorAnalysisConfig config,
      final ScheduledExecutorService scheduler,
      final Clock clock) {
    this.redisClient = requireNonNull(redisClient);
    this.updateBehaviorScript = requireNonNull(updateBehaviorScript);
    this.getBehaviorScript = requireNonNull(getBehaviorScript);
    this.config = requireNonNull(config);
    this.clock = requireNonNull(clock);
    this.recentPatterns = new ConcurrentHashMap<>();

    this.suspiciousActivityCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "suspiciousActivity"));
    this.behaviorAnalysisCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "analysis"));

    // Schedule periodic cleanup and analysis
    scheduler.scheduleAtFixedRate(
        this::performPeriodicAnalysis,
        config.analysisInterval().toSeconds(),
        config.analysisInterval().toSeconds(),
        TimeUnit.SECONDS
    );
  }

  /**
   * Records a user action for behavior analysis.
   */
  public CompletionStage<Void> recordAction(final BehaviorEvent event) {
    behaviorAnalysisCounter.increment();
    
    return updateBehaviorData(event)
        .thenCompose(ignored -> analyzePattern(event))
        .thenRun(() -> {
          // Update local pattern cache
          final String key = getPatternKey(event);
          recentPatterns.compute(key, (k, existing) -> {
            if (existing == null) {
              return new BehaviorPattern(event.timestamp(), 1, event.actionType());
            } else {
              return existing.withNewAction(event.timestamp(), event.actionType());
            }
          });
        });
  }

  /**
   * Analyzes behavior and returns a risk score for the given identifier.
   */
  public CompletionStage<BehaviorRiskScore> analyzeRisk(final String identifier) {
    return getBehaviorData(identifier)
        .thenApply(this::calculateRiskScore)
        .exceptionally(throwable -> {
          logger.warn("Failed to analyze risk for identifier: {}", identifier, throwable);
          return BehaviorRiskScore.neutral();
        });
  }

  /**
   * Checks if the given identifier exhibits suspicious patterns.
   */
  public CompletionStage<Boolean> isSuspicious(final String identifier) {
    return analyzeRisk(identifier)
        .thenApply(riskScore -> riskScore.riskLevel() >= config.suspiciousThreshold());
  }

  /**
   * Gets behavioral rate limit multiplier based on risk assessment.
   */
  public CompletionStage<Double> getBehaviorMultiplier(final String identifier) {
    return analyzeRisk(identifier)
        .thenApply(riskScore -> {
          if (riskScore.riskLevel() >= config.highRiskThreshold()) {
            return config.highRiskMultiplier();
          } else if (riskScore.riskLevel() >= config.mediumRiskThreshold()) {
            return config.mediumRiskMultiplier();
          } else if (riskScore.riskLevel() <= config.lowRiskThreshold()) {
            return config.lowRiskMultiplier();
          } else {
            return 1.0; // Neutral multiplier
          }
        });
  }

  private CompletionStage<Void> updateBehaviorData(final BehaviorEvent event) {
    final List<String> keys = List.of(behaviorKey(event.identifier()));
    final List<String> arguments = List.of(
        event.actionType().name(),
        String.valueOf(event.timestamp().toEpochMilli()),
        event.ipAddress(),
        event.userAgent(),
        String.valueOf(config.maxHistorySize()),
        String.valueOf(config.dataRetentionPeriod().toMillis())
    );

    return updateBehaviorScript.executeAsync(keys, arguments)
        .thenRun(() -> {});
  }

  private CompletionStage<BehaviorData> getBehaviorData(final String identifier) {
    final List<String> keys = List.of(behaviorKey(identifier));
    final List<String> arguments = List.of(
        String.valueOf(clock.millis()),
        String.valueOf(config.analysisWindow().toMillis())
    );

    return getBehaviorScript.executeAsync(keys, arguments)
        .thenApply(result -> {
          if (result instanceof List<?> list && !list.isEmpty()) {
            return parseBehaviorData(list);
          }
          return BehaviorData.empty();
        });
  }

  private CompletionStage<Void> analyzePattern(final BehaviorEvent event) {
    return CompletableFuture.runAsync(() -> {
      final BehaviorPattern pattern = recentPatterns.get(getPatternKey(event));
      if (pattern != null && detectSuspiciousPattern(pattern, event)) {
        suspiciousActivityCounter.increment();
        logger.warn("Suspicious behavior detected for {}: {}", 
            event.identifier(), pattern);
      }
    });
  }

  private boolean detectSuspiciousPattern(final BehaviorPattern pattern, final BehaviorEvent event) {
    // Check for rapid successive actions
    if (pattern.actionCount() > config.rapidActionThreshold() &&
        Duration.between(pattern.firstAction(), event.timestamp())
            .compareTo(config.rapidActionWindow()) < 0) {
      return true;
    }

    // Check for unusual action sequences
    if (isUnusualActionSequence(pattern, event)) {
      return true;
    }

    // Check for time-based anomalies
    return isUnusualTiming(pattern, event);
  }

  private boolean isUnusualActionSequence(final BehaviorPattern pattern, final BehaviorEvent event) {
    // Implement logic to detect unusual sequences of actions
    // For example, registration followed immediately by high-volume messaging
    return pattern.lastActionType() == ActionType.REGISTRATION &&
           event.actionType() == ActionType.MESSAGE &&
           Duration.between(pattern.lastActionTime(), event.timestamp())
               .compareTo(Duration.ofMinutes(1)) < 0;
  }

  private boolean isUnusualTiming(final BehaviorPattern pattern, final BehaviorEvent event) {
    // Check for actions at unusual hours or with unusual frequency
    final int hour = event.timestamp().atZone(clock.getZone()).getHour();
    return (hour < 2 || hour > 23) && pattern.actionCount() > config.nightTimeActionThreshold();
  }

  private BehaviorRiskScore calculateRiskScore(final BehaviorData data) {
    double riskScore = 0.0;

    // Factor in action frequency
    if (data.actionCount() > config.highActivityThreshold()) {
      riskScore += 0.3;
    }

    // Factor in IP diversity
    if (data.uniqueIpCount() > config.maxUniqueIpsThreshold()) {
      riskScore += 0.4;
    }

    // Factor in user agent diversity
    if (data.uniqueUserAgentCount() > config.maxUserAgentsThreshold()) {
      riskScore += 0.2;
    }

    // Factor in time patterns
    if (data.hasUnusualTimePatterns()) {
      riskScore += 0.1;
    }

    return new BehaviorRiskScore(
        Math.min(1.0, riskScore),
        data.actionCount(),
        data.uniqueIpCount(),
        data.analysisWindow()
    );
  }

  private BehaviorData parseBehaviorData(final List<?> redisResult) {
    // Parse Redis result into BehaviorData object
    // This would contain logic to extract action counts, IP addresses, etc.
    return BehaviorData.empty(); // Simplified for now
  }

  private void performPeriodicAnalysis() {
    try {
      // Clean up old patterns
      final Instant cutoff = clock.instant().minus(config.patternCacheRetention());
      recentPatterns.entrySet().removeIf(entry -> 
          entry.getValue().lastActionTime().isBefore(cutoff));

      logger.debug("Performed periodic behavior analysis cleanup");
    } catch (Exception e) {
      logger.warn("Failed to perform periodic behavior analysis", e);
    }
  }

  private String getPatternKey(final BehaviorEvent event) {
    return event.identifier() + ":" + event.ipAddress();
  }

  private static String behaviorKey(final String identifier) {
    return "behavior::" + identifier;
  }

  public enum ActionType {
    REGISTRATION,
    MESSAGE,
    ATTACHMENT_UPLOAD,
    PROFILE_UPDATE,
    KEY_EXCHANGE,
    CAPTCHA_ATTEMPT,
    LOGIN_ATTEMPT,
    API_CALL
  }
}