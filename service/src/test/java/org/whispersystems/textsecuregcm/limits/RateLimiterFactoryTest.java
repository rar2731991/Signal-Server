/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.redis.RedisClusterExtension;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;

class RateLimiterFactoryTest {

  private RateLimiterFactory factory;
  private ScheduledExecutorService retryExecutor;
  private DynamicConfigurationManager<DynamicConfiguration> mockConfigManager;
  private SystemMetrics mockSystemMetrics;

  @RegisterExtension
  private static final RedisClusterExtension REDIS_CLUSTER_EXTENSION = RedisClusterExtension.builder().build();

  @BeforeEach
  void setUp() {
    retryExecutor = Executors.newSingleThreadScheduledExecutor();
    mockConfigManager = mock(DynamicConfigurationManager.class);
    mockSystemMetrics = mock(SystemMetrics.class);

    final DynamicConfiguration mockConfig = mock(DynamicConfiguration.class);
    when(mockConfigManager.getConfiguration()).thenReturn(mockConfig);
    when(mockConfig.getLimits()).thenReturn(java.util.Map.of());

    factory = new RateLimiterFactory(
        mockConfigManager,
        REDIS_CLUSTER_EXTENSION.getRedisCluster(),
        retryExecutor,
        Clock.systemUTC(),
        mockSystemMetrics);
  }

  @AfterEach
  void tearDown() {
    retryExecutor.shutdown();
  }

  @Test
  void createTokenBucketRateLimiter() {
    final RateLimiterDescriptor descriptor = new TestRateLimiterDescriptor(
        "test", new RateLimiterConfig(10, Duration.ofSeconds(1), false, RateLimitingAlgorithm.TOKEN_BUCKET));

    final RateLimiter rateLimiter = factory.createRateLimiter(descriptor);

    assertInstanceOf(DynamicRateLimiter.class, rateLimiter);
  }

  @Test
  void createSlidingWindowRateLimiter() {
    final RateLimiterDescriptor descriptor = new TestRateLimiterDescriptor(
        "test", new RateLimiterConfig(10, Duration.ofSeconds(1), false, RateLimitingAlgorithm.SLIDING_WINDOW));

    final RateLimiter rateLimiter = factory.createRateLimiter(descriptor);

    assertInstanceOf(SlidingWindowRateLimiter.class, rateLimiter);
  }

  @Test
  void createFixedWindowRateLimiter() {
    final RateLimiterDescriptor descriptor = new TestRateLimiterDescriptor(
        "test", new RateLimiterConfig(10, Duration.ofSeconds(1), false, RateLimitingAlgorithm.FIXED_WINDOW));

    final RateLimiter rateLimiter = factory.createRateLimiter(descriptor);

    assertInstanceOf(FixedWindowRateLimiter.class, rateLimiter);
  }

  @Test
  void createAdaptiveRateLimiter() {
    final RateLimiterDescriptor descriptor = new TestRateLimiterDescriptor(
        "test", new RateLimiterConfig(10, Duration.ofSeconds(1), false, RateLimitingAlgorithm.ADAPTIVE));

    final RateLimiter rateLimiter = factory.createRateLimiter(descriptor);

    assertInstanceOf(AdaptiveRateLimiter.class, rateLimiter);
  }

  @Test
  void createDefaultTokenBucketRateLimiter() {
    // Test that default algorithm is TOKEN_BUCKET
    final RateLimiterDescriptor descriptor = new TestRateLimiterDescriptor(
        "test", new RateLimiterConfig(10, Duration.ofSeconds(1), false));

    final RateLimiter rateLimiter = factory.createRateLimiter(descriptor);

    assertInstanceOf(DynamicRateLimiter.class, rateLimiter);
  }

  private static class TestRateLimiterDescriptor implements RateLimiterDescriptor {
    private final String id;
    private final RateLimiterConfig config;

    TestRateLimiterDescriptor(final String id, final RateLimiterConfig config) {
      this.id = id;
      this.config = config;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public RateLimiterConfig defaultConfig() {
      return config;
    }
  }
}