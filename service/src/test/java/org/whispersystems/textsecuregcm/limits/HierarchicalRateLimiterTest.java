/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.MockUtils;
import org.whispersystems.textsecuregcm.util.MutableClock;

public class HierarchicalRateLimiterTest {

  private MutableClock clock;
  private ClusterLuaScript validateScript;
  private FaultTolerantRedisClusterClient cluster;
  private ScheduledExecutorService retryExecutor;
  private Function<String, UserTier> userTierResolver;
  private HierarchicalRateLimiter hierarchicalRateLimiter;

  @BeforeEach
  void setUp() {
    clock = MockUtils.mutableClock(0);
    validateScript = mock(ClusterLuaScript.class);
    cluster = mock(FaultTolerantRedisClusterClient.class);
    retryExecutor = mock(ScheduledExecutorService.class);

    // Mock successful validation by default
    when(validateScript.execute(any(), any())).thenReturn(0L);

    // Create a simple tier resolver for testing
    userTierResolver = key -> {
      if (key.contains("premium")) return UserTier.PREMIUM;
      if (key.contains("enterprise")) return UserTier.ENTERPRISE;
      if (key.contains("internal")) return UserTier.INTERNAL;
      return UserTier.FREE;
    };

    hierarchicalRateLimiter = new HierarchicalRateLimiter(
        "test",
        userTierResolver,
        () -> new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock
    );
  }

  @Test
  void testFreeUserConfiguration() {
    RateLimiterConfig freeConfig = hierarchicalRateLimiter.getConfigForTier(UserTier.FREE);
    assertEquals(100, freeConfig.bucketSize()); // Base bucket size
  }

  @Test
  void testPremiumUserConfiguration() {
    RateLimiterConfig premiumConfig = hierarchicalRateLimiter.getConfigForTier(UserTier.PREMIUM);
    assertEquals(200, premiumConfig.bucketSize()); // 2x multiplier
  }

  @Test
  void testEnterpriseUserConfiguration() {
    RateLimiterConfig enterpriseConfig = hierarchicalRateLimiter.getConfigForTier(UserTier.ENTERPRISE);
    assertEquals(500, enterpriseConfig.bucketSize()); // 5x multiplier
  }

  @Test
  void testInternalUserConfiguration() {
    RateLimiterConfig internalConfig = hierarchicalRateLimiter.getConfigForTier(UserTier.INTERNAL);
    assertEquals(1000, internalConfig.bucketSize()); // 10x multiplier
  }

  @Test
  void testUserTierResolution() throws RateLimitExceededException {
    // Test different user tiers are resolved correctly
    hierarchicalRateLimiter.validate("free-user-key", 1);
    hierarchicalRateLimiter.validate("premium-user-key", 1);
    hierarchicalRateLimiter.validate("enterprise-user-key", 1);
    hierarchicalRateLimiter.validate("internal-user-key", 1);
    
    // No exceptions should be thrown for valid requests
  }

  @Test
  void testRateLimitExceptionPropagation() {
    // Mock rate limit exceeded
    when(validateScript.execute(any(), any())).thenReturn(50L);

    assertThrows(RateLimitExceededException.class, () -> {
      hierarchicalRateLimiter.validate("free-user-key", 100);
    });
  }

  @Test
  void testUuidBasedResolver() {
    UUID freeUserUuid = UUID.randomUUID();
    UUID premiumUserUuid = UUID.randomUUID();
    
    Function<UUID, UserTier> tierLookup = uuid -> {
      if (uuid.equals(premiumUserUuid)) return UserTier.PREMIUM;
      return UserTier.FREE;
    };
    
    Function<String, UserTier> resolver = HierarchicalRateLimiter.createUuidBasedResolver(tierLookup);
    
    assertEquals(UserTier.FREE, resolver.apply(freeUserUuid.toString()));
    assertEquals(UserTier.PREMIUM, resolver.apply(premiumUserUuid.toString()));
    assertEquals(UserTier.FREE, resolver.apply("invalid-uuid"));
  }

  @Test
  void testUuidBasedResolverWithComplexKeys() {
    UUID premiumUserUuid = UUID.randomUUID();
    
    Function<UUID, UserTier> tierLookup = uuid -> {
      if (uuid.equals(premiumUserUuid)) return UserTier.PREMIUM;
      return UserTier.FREE;
    };
    
    Function<String, UserTier> resolver = HierarchicalRateLimiter.createUuidBasedResolver(tierLookup);
    
    // Test key with UUID in different positions
    assertEquals(UserTier.PREMIUM, resolver.apply(premiumUserUuid + "__suffix"));
    assertEquals(UserTier.PREMIUM, resolver.apply("prefix__" + premiumUserUuid));
    assertEquals(UserTier.PREMIUM, resolver.apply("prefix__" + premiumUserUuid + "__suffix"));
  }

  @Test
  void testTierResolverException() throws RateLimitExceededException {
    // Create a resolver that throws exceptions
    Function<String, UserTier> faultyResolver = key -> {
      throw new RuntimeException("Tier resolution failure");
    };

    HierarchicalRateLimiter faultyHierarchicalRateLimiter = new HierarchicalRateLimiter(
        "test-faulty",
        faultyResolver,
        () -> new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        validateScript,
        cluster,
        retryExecutor,
        clock
    );

    // Should not throw exception and should default to FREE tier
    faultyHierarchicalRateLimiter.validate("test-key", 1);
  }

  @Test
  void testUserTierEnum() {
    assertEquals(1.0, UserTier.FREE.getMultiplier(), 0.001);
    assertEquals(2.0, UserTier.PREMIUM.getMultiplier(), 0.001);
    assertEquals(5.0, UserTier.ENTERPRISE.getMultiplier(), 0.001);
    assertEquals(10.0, UserTier.INTERNAL.getMultiplier(), 0.001);

    assertEquals("free", UserTier.FREE.getIdentifier());
    assertEquals("premium", UserTier.PREMIUM.getIdentifier());
    assertEquals("enterprise", UserTier.ENTERPRISE.getIdentifier());
    assertEquals("internal", UserTier.INTERNAL.getIdentifier());
  }

  @Test
  void testUserTierFromIdentifier() {
    assertEquals(UserTier.FREE, UserTier.fromIdentifier("free"));
    assertEquals(UserTier.PREMIUM, UserTier.fromIdentifier("premium"));
    assertEquals(UserTier.ENTERPRISE, UserTier.fromIdentifier("enterprise"));
    assertEquals(UserTier.INTERNAL, UserTier.fromIdentifier("internal"));
    
    // Case insensitive
    assertEquals(UserTier.PREMIUM, UserTier.fromIdentifier("PREMIUM"));
    
    // Unknown identifier defaults to FREE
    assertEquals(UserTier.FREE, UserTier.fromIdentifier("unknown"));
    assertEquals(UserTier.FREE, UserTier.fromIdentifier(null));
  }

  @Test
  void testBaseConfiguration() {
    RateLimiterConfig baseConfig = hierarchicalRateLimiter.config();
    assertEquals(100, baseConfig.bucketSize());
    assertEquals(Duration.ofSeconds(1), baseConfig.permitRegenerationDuration());
  }
}