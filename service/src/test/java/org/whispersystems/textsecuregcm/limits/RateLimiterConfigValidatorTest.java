/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.limits.RateLimiterConfigValidator.ValidationResult;

class RateLimiterConfigValidatorTest {

  @Test
  void testValidTokenBucketConfig() {
    final RateLimiterConfig config = new RateLimiterConfig(100, Duration.ofSeconds(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertTrue(result.isValid());
    assertFalse(result.hasWarnings());
  }

  @Test
  void testInvalidBucketSize() {
    final RateLimiterConfig config = new RateLimiterConfig(0, Duration.ofSeconds(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Bucket size must be at least 1"));
  }

  @Test
  void testTooLargeBucketSize() {
    final RateLimiterConfig config = new RateLimiterConfig(2_000_000, Duration.ofSeconds(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Bucket size must be at most 1000000"));
  }

  @Test
  void testInvalidPermitRegenerationDuration() {
    final RateLimiterConfig config = new RateLimiterConfig(100, Duration.ZERO, false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Permit regeneration duration must be at least"));
  }

  @Test
  void testTooLongPermitRegenerationDuration() {
    final RateLimiterConfig config = new RateLimiterConfig(100, Duration.ofDays(10), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Permit regeneration duration must be at most"));
  }

  @Test
  void testTooHighRate() {
    final RateLimiterConfig config = new RateLimiterConfig(100, Duration.ofNanos(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Rate per second is too high"));
  }

  @Test
  void testLargeBucketSizeWarning() {
    final RateLimiterConfig config = new RateLimiterConfig(50_000, Duration.ofSeconds(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("Large bucket size"));
  }

  @Test
  void testFastRegenerationWarning() {
    final RateLimiterConfig config = new RateLimiterConfig(100, Duration.ofMillis(5), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("Very fast permit regeneration"));
  }

  @Test
  void testFailOpenWarning() {
    final RateLimiterConfig config = new RateLimiterConfig(100, Duration.ofSeconds(1), true);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("Fail-open mode enabled"));
  }

  @Test
  void testValidSlidingWindowConfig() {
    final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(100, Duration.ofMinutes(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertTrue(result.isValid());
    assertFalse(result.hasWarnings());
  }

  @Test
  void testInvalidMaxRequests() {
    final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(0, Duration.ofMinutes(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Max requests must be at least 1"));
  }

  @Test
  void testInvalidWindowDuration() {
    final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(100, Duration.ZERO, false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Window duration must be positive"));
  }

  @Test
  void testSlidingWindowTooHighRate() {
    final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(200_000, Duration.ofSeconds(1), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Average rate per second is too high"));
  }

  @Test
  void testLongWindowDurationWarning() {
    final SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(100, Duration.ofHours(2), false);
    final ValidationResult result = RateLimiterConfigValidator.validate(config);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("Long window duration"));
  }

  @Test
  void testCompatibilityValidation() {
    final List<RateLimiterConfig> configs = List.of(
        new RateLimiterConfig(100, Duration.ofSeconds(1), true),
        new RateLimiterConfig(200, Duration.ofSeconds(1), false)
    );
    
    final ValidationResult result = RateLimiterConfigValidator.validateCompatibility(configs);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("Mixed fail-open and fail-closed"));
  }

  @Test
  void testVeryDifferentRatesWarning() {
    final List<RateLimiterConfig> configs = List.of(
        new RateLimiterConfig(1, Duration.ofHours(1), false),  // Very slow rate
        new RateLimiterConfig(1000, Duration.ofMillis(1), false)  // Very fast rate
    );
    
    final ValidationResult result = RateLimiterConfigValidator.validateCompatibility(configs);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("very different rates"));
  }

  @Test
  void testValidNaming() {
    final Set<String> names = Set.of("userMessages", "ipLimiter", "globalLimit");
    final ValidationResult result = RateLimiterConfigValidator.validateNaming(names);
    
    assertTrue(result.isValid());
    assertFalse(result.hasWarnings());
  }

  @Test
  void testInvalidNaming() {
    final Set<String> names = Set.of("", "123invalid", "invalid-name", "way_too_long_name_that_exceeds_the_maximum_allowed_length_for_rate_limiter_names_and_should_fail_validation");
    final ValidationResult result = RateLimiterConfigValidator.validateNaming(names);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("cannot be null or empty"));
    assertTrue(result.getErrorSummary().contains("invalid characters"));
    assertTrue(result.getErrorSummary().contains("too long"));
  }

  @Test
  void testDuplicateNamesError() {
    final Set<String> names = Set.of("userLimit", "UserLimit");  // Case-insensitive duplicates
    final ValidationResult result = RateLimiterConfigValidator.validateNaming(names);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Duplicate rate limiter names"));
  }

  @Test
  void testTestNamingWarning() {
    final Set<String> names = Set.of("userTestLimit");
    final ValidationResult result = RateLimiterConfigValidator.validateNaming(names);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("contains 'test' but doesn't start with it"));
  }

  @Test
  void testResourceImpactValidation() {
    final List<RateLimiterConfig> configs = List.of(
        new RateLimiterConfig(1000, Duration.ofSeconds(1), false),
        new RateLimiterConfig(500, Duration.ofSeconds(2), false)
    );
    
    final ValidationResult result = RateLimiterConfigValidator.validateResourceImpact(configs, 10_000);
    
    assertTrue(result.isValid());
    // May or may not have warnings depending on the estimated resource usage
  }

  @Test
  void testHighResourceImpactWarning() {
    final List<RateLimiterConfig> configs = List.of(
        new RateLimiterConfig(100_000, Duration.ofSeconds(1), false)  // Very large bucket
    );
    
    final ValidationResult result = RateLimiterConfigValidator.validateResourceImpact(configs, 100_000);
    
    assertTrue(result.isValid());
    assertTrue(result.hasWarnings());
    assertTrue(result.getWarningSummary().contains("memory usage is high") || 
               result.getWarningSummary().contains("operations per second is high"));
  }

  @Test
  void testInvalidConcurrentUsers() {
    final List<RateLimiterConfig> configs = List.of(
        new RateLimiterConfig(100, Duration.ofSeconds(1), false)
    );
    
    final ValidationResult result = RateLimiterConfigValidator.validateResourceImpact(configs, 0);
    
    assertFalse(result.isValid());
    assertTrue(result.getErrorSummary().contains("Expected concurrent users must be positive"));
  }

  @Test
  void testValidationResultMethods() {
    final ValidationResult validResult = new ValidationResult(List.of(), List.of());
    assertTrue(validResult.isValid());
    assertFalse(validResult.hasWarnings());
    assertTrue(validResult.getFullSummary().contains("Configuration is valid"));

    final ValidationResult errorResult = new ValidationResult(List.of("Error 1", "Error 2"), List.of("Warning 1"));
    assertFalse(errorResult.isValid());
    assertTrue(errorResult.hasWarnings());
    assertTrue(errorResult.getFullSummary().contains("ERRORS:"));
    assertTrue(errorResult.getFullSummary().contains("WARNINGS:"));
    assertTrue(errorResult.getFullSummary().contains("Error 1"));
    assertTrue(errorResult.getFullSummary().contains("Warning 1"));
  }
}