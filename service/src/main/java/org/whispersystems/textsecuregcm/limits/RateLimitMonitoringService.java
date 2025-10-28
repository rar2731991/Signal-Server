/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.whispersystems.textsecuregcm.limits.RateLimitMetrics.KeyMetric;

/**
 * Service for monitoring and managing rate limiters.
 * Provides insights into rate limiting behavior and health status.
 */
public class RateLimitMonitoringService {

  private final Map<String, RateLimitMetrics> metricsRegistry = new ConcurrentHashMap<>();
  private final Map<String, RateLimiter> rateLimiterRegistry = new ConcurrentHashMap<>();

  /**
   * Register a rate limiter for monitoring.
   */
  public void registerRateLimiter(final String name, final RateLimiter rateLimiter, final String algorithm) {
    rateLimiterRegistry.put(name, rateLimiter);
    metricsRegistry.put(name, new RateLimitMetrics(name, algorithm));
  }

  /**
   * Get metrics for a specific rate limiter.
   */
  public RateLimitMetrics getMetrics(final String name) {
    return metricsRegistry.get(name);
  }

  /**
   * Get status information for all rate limiters.
   */
  public RateLimitStatus getOverallStatus() {
    final Map<String, RateLimiterInfo> rateLimiters = metricsRegistry.entrySet().stream()
        .collect(Collectors.toMap(
            Map.Entry::getKey,
            entry -> createRateLimiterInfo(entry.getKey(), entry.getValue())
        ));

    return new RateLimitStatus(
        Instant.now(),
        rateLimiters,
        calculateOverallHealth(rateLimiters)
    );
  }

  /**
   * Get status for a specific rate limiter.
   */
  public RateLimiterInfo getRateLimiterStatus(final String name) {
    final RateLimitMetrics metrics = metricsRegistry.get(name);
    if (metrics == null) {
      return null;
    }
    return createRateLimiterInfo(name, metrics);
  }

  /**
   * Get top violating keys across all rate limiters.
   */
  public List<KeyViolationInfo> getTopViolatingKeys(final int limit) {
    return metricsRegistry.entrySet().stream()
        .flatMap(entry -> {
          final String rateLimiterName = entry.getKey();
          final RateLimitMetrics metrics = entry.getValue();
          return metrics.getTopViolatingKeys(limit).stream()
              .map(keyMetric -> new KeyViolationInfo(
                  rateLimiterName,
                  keyMetric.key(),
                  keyMetric.count(),
                  metrics.getRequestsForKey(keyMetric.key())
              ));
        })
        .sorted((a, b) -> Long.compare(b.violations(), a.violations()))
        .limit(limit)
        .toList();
  }

  /**
   * Clear a specific rate limiter.
   */
  public boolean clearRateLimiter(final String name, final String key) {
    final RateLimiter rateLimiter = rateLimiterRegistry.get(name);
    if (rateLimiter == null) {
      return false;
    }
    
    rateLimiter.clear(key);
    return true;
  }

  /**
   * Check if a rate limiter has available permits.
   */
  public Boolean checkAvailablePermits(final String name, final String key, final int permits) {
    final RateLimiter rateLimiter = rateLimiterRegistry.get(name);
    if (rateLimiter == null) {
      return null;
    }
    
    return rateLimiter.hasAvailablePermits(key, permits);
  }

  /**
   * Get health check information.
   */
  public HealthCheckResult performHealthCheck() {
    final List<String> unhealthyLimiters = metricsRegistry.entrySet().stream()
        .filter(entry -> {
          final RateLimitMetrics metrics = entry.getValue();
          // Consider a rate limiter unhealthy if violation rate > 50%
          return metrics.getViolationRate() > 0.5;
        })
        .map(Map.Entry::getKey)
        .toList();

    final boolean healthy = unhealthyLimiters.isEmpty();
    final String message = healthy 
        ? "All rate limiters are healthy"
        : "Unhealthy rate limiters: " + String.join(", ", unhealthyLimiters);

    return new HealthCheckResult(healthy, message, Instant.now());
  }

  private RateLimiterInfo createRateLimiterInfo(final String name, final RateLimitMetrics metrics) {
    final RateLimiter rateLimiter = rateLimiterRegistry.get(name);
    final RateLimiterConfig config = rateLimiter != null ? rateLimiter.config() : null;

    return new RateLimiterInfo(
        name,
        config,
        metrics.getCurrentUtilization(),
        metrics.getPeakUtilization(),
        metrics.getViolationRate(),
        metrics.getTotalPermitsConsumed(),
        metrics.getTopViolatingKeys(5),
        metrics.getTopRequestingKeys(5)
    );
  }

  private String calculateOverallHealth(final Map<String, RateLimiterInfo> rateLimiters) {
    final long unhealthyCount = rateLimiters.values().stream()
        .mapToLong(info -> info.violationRate() > 0.5 ? 1 : 0)
        .sum();

    if (unhealthyCount == 0) {
      return "HEALTHY";
    } else if (unhealthyCount < rateLimiters.size() / 2) {
      return "DEGRADED";
    } else {
      return "UNHEALTHY";
    }
  }

  /**
   * Overall rate limiting status.
   */
  public record RateLimitStatus(
      @JsonProperty("timestamp") Instant timestamp,
      @JsonProperty("rateLimiters") Map<String, RateLimiterInfo> rateLimiters,
      @JsonProperty("overallHealth") String overallHealth
  ) {}

  /**
   * Information about a specific rate limiter.
   */
  public record RateLimiterInfo(
      @JsonProperty("name") String name,
      @JsonProperty("config") RateLimiterConfig config,
      @JsonProperty("currentUtilization") double currentUtilization,
      @JsonProperty("peakUtilization") double peakUtilization,
      @JsonProperty("violationRate") double violationRate,
      @JsonProperty("totalPermitsConsumed") long totalPermitsConsumed,
      @JsonProperty("topViolatingKeys") List<KeyMetric> topViolatingKeys,
      @JsonProperty("topRequestingKeys") List<KeyMetric> topRequestingKeys
  ) {}

  /**
   * Information about key violations across rate limiters.
   */
  public record KeyViolationInfo(
      @JsonProperty("rateLimiter") String rateLimiter,
      @JsonProperty("key") String key,
      @JsonProperty("violations") long violations,
      @JsonProperty("totalRequests") long totalRequests
  ) {}

  /**
   * Health check result.
   */
  public record HealthCheckResult(
      @JsonProperty("healthy") boolean healthy,
      @JsonProperty("message") String message,
      @JsonProperty("timestamp") Instant timestamp
  ) {}
}