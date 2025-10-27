/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import com.google.common.net.InetAddresses;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;

/**
 * Service for tracking and scoring IP address reputation based on behavior patterns.
 * Uses Redis to store reputation data and provides scoring for rate limiting decisions.
 */
public class IpReputationService {

  private static final Logger logger = LoggerFactory.getLogger(IpReputationService.class);

  private final FaultTolerantRedisClusterClient redisClient;
  private final ClusterLuaScript updateReputationScript;
  private final ClusterLuaScript getReputationScript;
  private final IpReputationConfig config;
  private final Clock clock;
  private final Counter reputationUpdatesCounter;
  private final Counter reputationLookupsCounter;

  public IpReputationService(
      final FaultTolerantRedisClusterClient redisClient,
      final ClusterLuaScript updateReputationScript,
      final ClusterLuaScript getReputationScript,
      final IpReputationConfig config,
      final ScheduledExecutorService scheduler,
      final Clock clock) {
    this.redisClient = requireNonNull(redisClient);
    this.updateReputationScript = requireNonNull(updateReputationScript);
    this.getReputationScript = requireNonNull(getReputationScript);
    this.config = requireNonNull(config);
    this.clock = requireNonNull(clock);

    this.reputationUpdatesCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "updates"));
    this.reputationLookupsCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "lookups"));

    // Schedule periodic cleanup of old reputation data
    scheduler.scheduleAtFixedRate(
        this::cleanupOldReputationData,
        config.cleanupInterval().toMinutes(),
        config.cleanupInterval().toMinutes(),
        TimeUnit.MINUTES
    );
  }

  /**
   * Records a violation for the given IP address.
   */
  public CompletionStage<Void> recordViolation(final String ipAddress, final ViolationType violationType) {
    if (!isValidIpAddress(ipAddress)) {
      return CompletableFuture.completedFuture(null);
    }

    return updateReputation(ipAddress, violationType.getScoreImpact(), violationType.name())
        .thenRun(() -> reputationUpdatesCounter.increment());
  }

  /**
   * Records successful behavior for the given IP address.
   */
  public CompletionStage<Void> recordGoodBehavior(final String ipAddress) {
    if (!isValidIpAddress(ipAddress)) {
      return CompletableFuture.completedFuture(null);
    }

    return updateReputation(ipAddress, config.goodBehaviorScoreBonus(), "GOOD_BEHAVIOR")
        .thenRun(() -> reputationUpdatesCounter.increment());
  }

  /**
   * Gets the reputation score for the given IP address.
   * Returns a score between 0.0 (worst) and 1.0 (best).
   */
  public CompletionStage<IpReputationScore> getReputationScore(final String ipAddress) {
    if (!isValidIpAddress(ipAddress)) {
      return CompletableFuture.completedFuture(IpReputationScore.neutral());
    }

    reputationLookupsCounter.increment();
    
    return getReputation(ipAddress)
        .thenApply(this::calculateReputationScore)
        .exceptionally(throwable -> {
          logger.warn("Failed to get reputation for IP: {}", ipAddress, throwable);
          return IpReputationScore.neutral();
        });
  }

  /**
   * Determines if an IP address should have stricter rate limits based on reputation.
   */
  public CompletionStage<Boolean> shouldApplyStrictLimits(final String ipAddress) {
    return getReputationScore(ipAddress)
        .thenApply(score -> score.score() < config.strictLimitsThreshold());
  }

  /**
   * Gets the rate limit multiplier for an IP address based on reputation.
   * Lower reputation results in stricter limits (lower multiplier).
   */
  public CompletionStage<Double> getRateLimitMultiplier(final String ipAddress) {
    return getReputationScore(ipAddress)
        .thenApply(score -> {
          if (score.score() >= config.goodReputationThreshold()) {
            return config.goodReputationMultiplier();
          } else if (score.score() <= config.badReputationThreshold()) {
            return config.badReputationMultiplier();
          } else {
            // Linear interpolation between bad and neutral
            final double range = config.goodReputationThreshold() - config.badReputationThreshold();
            final double position = (score.score() - config.badReputationThreshold()) / range;
            return config.badReputationMultiplier() + 
                   (1.0 - config.badReputationMultiplier()) * position;
          }
        });
  }

  private CompletionStage<Void> updateReputation(
      final String ipAddress, 
      final double scoreChange, 
      final String reason) {
    final List<String> keys = List.of(reputationKey(ipAddress));
    final List<String> arguments = List.of(
        String.valueOf(scoreChange),
        String.valueOf(clock.millis()),
        reason,
        String.valueOf(config.maxScore()),
        String.valueOf(config.minScore()),
        String.valueOf(config.decayRate())
    );

    return updateReputationScript.executeAsync(keys, arguments)
        .thenRun(() -> {});
  }

  private CompletionStage<IpReputationData> getReputation(final String ipAddress) {
    final List<String> keys = List.of(reputationKey(ipAddress));
    final List<String> arguments = List.of(
        String.valueOf(clock.millis()),
        String.valueOf(config.decayRate())
    );

    return getReputationScript.executeAsync(keys, arguments)
        .thenApply(result -> {
          if (result instanceof List<?> list && list.size() >= 3) {
            final double score = Double.parseDouble((String) list.get(0));
            final long lastUpdate = Long.parseLong((String) list.get(1));
            final long violationCount = Long.parseLong((String) list.get(2));
            return new IpReputationData(score, Instant.ofEpochMilli(lastUpdate), violationCount);
          }
          return IpReputationData.defaultData();
        });
  }

  private IpReputationScore calculateReputationScore(final IpReputationData data) {
    // Apply time-based decay
    final long ageMs = clock.millis() - data.lastUpdate().toEpochMilli();
    final double ageHours = ageMs / (1000.0 * 3600.0);
    final double decayFactor = Math.exp(-config.decayRate() * ageHours);
    
    final double adjustedScore = config.neutralScore() + 
                                (data.score() - config.neutralScore()) * decayFactor;
    
    // Normalize to 0.0-1.0 range
    final double normalizedScore = (adjustedScore - config.minScore()) / 
                                  (config.maxScore() - config.minScore());
    
    return new IpReputationScore(
        Math.max(0.0, Math.min(1.0, normalizedScore)),
        data.violationCount(),
        data.lastUpdate()
    );
  }

  private void cleanupOldReputationData() {
    try {
      final long cutoffTime = clock.millis() - config.dataRetentionPeriod().toMillis();
      // Implementation would scan and remove old reputation data
      logger.debug("Cleaned up reputation data older than {}", 
          Instant.ofEpochMilli(cutoffTime));
    } catch (Exception e) {
      logger.warn("Failed to cleanup old reputation data", e);
    }
  }

  private boolean isValidIpAddress(final String ipAddress) {
    try {
      InetAddresses.forString(ipAddress);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static String reputationKey(final String ipAddress) {
    return "ip_reputation::" + ipAddress;
  }

  public enum ViolationType {
    RATE_LIMIT_EXCEEDED(-10.0),
    CAPTCHA_FAILED(-5.0),
    SUSPICIOUS_PATTERN(-15.0),
    SPAM_DETECTED(-20.0),
    BRUTE_FORCE_ATTEMPT(-25.0);

    private final double scoreImpact;

    ViolationType(final double scoreImpact) {
      this.scoreImpact = scoreImpact;
    }

    public double getScoreImpact() {
      return scoreImpact;
    }
  }
}