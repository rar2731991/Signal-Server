/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Validator for rate limiter configurations.
 * Provides comprehensive validation of rate limiting configurations to prevent
 * misconfigurations that could impact system stability or security.
 */
public class RateLimiterConfigValidator {

  private static final Duration MIN_PERMIT_REGENERATION_DURATION = Duration.ofMillis(1);
  private static final Duration MAX_PERMIT_REGENERATION_DURATION = Duration.ofDays(7);
  private static final int MIN_BUCKET_SIZE = 1;
  private static final int MAX_BUCKET_SIZE = 1_000_000;
  private static final double MAX_RATE_PER_SECOND = 100_000.0;

  /**
   * Validate a standard rate limiter configuration.
   */
  public static ValidationResult validate(final RateLimiterConfig config) {
    final List<String> errors = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    // Validate bucket size
    if (config.bucketSize() < MIN_BUCKET_SIZE) {
      errors.add("Bucket size must be at least " + MIN_BUCKET_SIZE + ", got: " + config.bucketSize());
    }
    if (config.bucketSize() > MAX_BUCKET_SIZE) {
      errors.add("Bucket size must be at most " + MAX_BUCKET_SIZE + ", got: " + config.bucketSize());
    }

    // Validate permit regeneration duration
    if (config.permitRegenerationDuration().compareTo(MIN_PERMIT_REGENERATION_DURATION) < 0) {
      errors.add("Permit regeneration duration must be at least " + MIN_PERMIT_REGENERATION_DURATION + 
                 ", got: " + config.permitRegenerationDuration());
    }
    if (config.permitRegenerationDuration().compareTo(MAX_PERMIT_REGENERATION_DURATION) > 0) {
      errors.add("Permit regeneration duration must be at most " + MAX_PERMIT_REGENERATION_DURATION + 
                 ", got: " + config.permitRegenerationDuration());
    }

    // Validate rate
    final double ratePerSecond = 1.0 / config.permitRegenerationDuration().toSeconds();
    if (ratePerSecond > MAX_RATE_PER_SECOND) {
      errors.add("Rate per second is too high: " + ratePerSecond + " (max: " + MAX_RATE_PER_SECOND + ")");
    }

    // Performance warnings
    if (config.bucketSize() > 10_000) {
      warnings.add("Large bucket size (" + config.bucketSize() + ") may impact memory usage");
    }
    if (config.permitRegenerationDuration().toMillis() < 10) {
      warnings.add("Very fast permit regeneration (" + config.permitRegenerationDuration() + 
                   ") may impact performance");
    }

    // Security warnings
    if (config.failOpen()) {
      warnings.add("Fail-open mode enabled - rate limiting will be disabled during Redis failures");
    }

    return new ValidationResult(errors, warnings);
  }

  /**
   * Validate a sliding window rate limiter configuration.
   */
  public static ValidationResult validate(final SlidingWindowRateLimiterConfig config) {
    final List<String> errors = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    // Validate max requests
    if (config.maxRequests() < 1) {
      errors.add("Max requests must be at least 1, got: " + config.maxRequests());
    }
    if (config.maxRequests() > MAX_BUCKET_SIZE) {
      errors.add("Max requests must be at most " + MAX_BUCKET_SIZE + ", got: " + config.maxRequests());
    }

    // Validate window duration
    if (config.windowDuration().isNegative() || config.windowDuration().isZero()) {
      errors.add("Window duration must be positive, got: " + config.windowDuration());
    }
    if (config.windowDuration().compareTo(MAX_PERMIT_REGENERATION_DURATION) > 0) {
      errors.add("Window duration must be at most " + MAX_PERMIT_REGENERATION_DURATION + 
                 ", got: " + config.windowDuration());
    }

    // Validate rate
    if (config.averageRatePerSecond() > MAX_RATE_PER_SECOND) {
      errors.add("Average rate per second is too high: " + config.averageRatePerSecond() + 
                 " (max: " + MAX_RATE_PER_SECOND + ")");
    }

    // Performance warnings
    if (config.windowDuration().toSeconds() > 3600) {
      warnings.add("Long window duration (" + config.windowDuration() + ") may impact memory usage");
    }
    if (config.maxRequests() > 10_000) {
      warnings.add("High max requests (" + config.maxRequests() + ") may impact performance");
    }

    // Security warnings
    if (config.failOpen()) {
      warnings.add("Fail-open mode enabled - rate limiting will be disabled during Redis failures");
    }

    return new ValidationResult(errors, warnings);
  }

  /**
   * Validate compatibility between multiple rate limiter configurations.
   */
  public static ValidationResult validateCompatibility(final List<RateLimiterConfig> configs) {
    final List<String> errors = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    if (configs.isEmpty()) {
      return new ValidationResult(errors, warnings);
    }

    // Check for conflicting fail-open settings
    final boolean hasFailOpen = configs.stream().anyMatch(RateLimiterConfig::failOpen);
    final boolean hasFailClosed = configs.stream().anyMatch(config -> !config.failOpen());
    
    if (hasFailOpen && hasFailClosed) {
      warnings.add("Mixed fail-open and fail-closed configurations detected - " +
                   "this may lead to inconsistent behavior during failures");
    }

    // Check for extremely different rates
    final double minRate = configs.stream()
        .mapToDouble(RateLimiterConfig::leakRatePerMillis)
        .min()
        .orElse(0.0);
    final double maxRate = configs.stream()
        .mapToDouble(RateLimiterConfig::leakRatePerMillis)
        .max()
        .orElse(0.0);

    if (maxRate > 0 && minRate > 0 && (maxRate / minRate) > 1000) {
      warnings.add("Rate limiter configurations have very different rates (min: " + 
                   minRate + ", max: " + maxRate + ") - this may indicate a configuration error");
    }

    return new ValidationResult(errors, warnings);
  }

  /**
   * Validate that rate limiter names follow naming conventions.
   */
  public static ValidationResult validateNaming(final Set<String> rateLimiterNames) {
    final List<String> errors = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    for (final String name : rateLimiterNames) {
      if (name == null || name.trim().isEmpty()) {
        errors.add("Rate limiter name cannot be null or empty");
        continue;
      }

      if (name.length() > 100) {
        errors.add("Rate limiter name too long: " + name + " (max 100 characters)");
      }

      if (!name.matches("^[a-zA-Z][a-zA-Z0-9_]*$")) {
        errors.add("Rate limiter name contains invalid characters: " + name + 
                   " (must start with letter, contain only letters, numbers, and underscores)");
      }

      if (name.toLowerCase().contains("test") && !name.toLowerCase().startsWith("test")) {
        warnings.add("Rate limiter name contains 'test' but doesn't start with it: " + name + 
                     " - consider using 'test' prefix for test configurations");
      }
    }

    // Check for duplicate names (case-insensitive)
    final Set<String> lowerCaseNames = rateLimiterNames.stream()
        .map(String::toLowerCase)
        .collect(java.util.stream.Collectors.toSet());
    
    if (lowerCaseNames.size() != rateLimiterNames.size()) {
      errors.add("Duplicate rate limiter names detected (case-insensitive comparison)");
    }

    return new ValidationResult(errors, warnings);
  }

  /**
   * Validate system resource impact of rate limiter configurations.
   */
  public static ValidationResult validateResourceImpact(final List<RateLimiterConfig> configs, 
                                                        final int expectedConcurrentUsers) {
    final List<String> errors = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    if (expectedConcurrentUsers <= 0) {
      errors.add("Expected concurrent users must be positive, got: " + expectedConcurrentUsers);
      return new ValidationResult(errors, warnings);
    }

    // Estimate memory usage
    long estimatedMemoryBytes = 0;
    for (final RateLimiterConfig config : configs) {
      // Rough estimate: each bucket uses ~100 bytes in Redis
      estimatedMemoryBytes += (long) config.bucketSize() * expectedConcurrentUsers * 100;
    }

    final long estimatedMemoryMB = estimatedMemoryBytes / (1024 * 1024);
    if (estimatedMemoryMB > 1000) {
      warnings.add("Estimated memory usage is high: " + estimatedMemoryMB + " MB for " + 
                   expectedConcurrentUsers + " concurrent users");
    }

    // Estimate Redis operations per second
    double totalOpsPerSecond = 0;
    for (final RateLimiterConfig config : configs) {
      // Estimate operations based on rate and expected usage
      final double ratePerSecond = config.leakRatePerMillis() * 1000;
      totalOpsPerSecond += ratePerSecond * expectedConcurrentUsers * 0.1; // Assume 10% active users
    }

    if (totalOpsPerSecond > 100_000) {
      warnings.add("Estimated Redis operations per second is high: " + (int) totalOpsPerSecond + 
                   " - consider Redis cluster scaling");
    }

    return new ValidationResult(errors, warnings);
  }

  /**
   * Result of configuration validation.
   */
  public record ValidationResult(List<String> errors, List<String> warnings) {
    
    public boolean isValid() {
      return errors.isEmpty();
    }

    public boolean hasWarnings() {
      return !warnings.isEmpty();
    }

    public String getErrorSummary() {
      if (errors.isEmpty()) {
        return "No errors";
      }
      return "Errors: " + String.join("; ", errors);
    }

    public String getWarningSummary() {
      if (warnings.isEmpty()) {
        return "No warnings";
      }
      return "Warnings: " + String.join("; ", warnings);
    }

    public String getFullSummary() {
      final StringBuilder sb = new StringBuilder();
      if (!errors.isEmpty()) {
        sb.append("ERRORS:\n");
        errors.forEach(error -> sb.append("  - ").append(error).append("\n"));
      }
      if (!warnings.isEmpty()) {
        if (sb.length() > 0) {
          sb.append("\n");
        }
        sb.append("WARNINGS:\n");
        warnings.forEach(warning -> sb.append("  - ").append(warning).append("\n"));
      }
      if (sb.length() == 0) {
        sb.append("Configuration is valid with no warnings.");
      }
      return sb.toString();
    }
  }
}