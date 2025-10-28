/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.whispersystems.textsecuregcm.configuration.dynamic.DynamicConfiguration;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimiterConfig;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.storage.DynamicConfigurationManager;
import org.whispersystems.textsecuregcm.util.MutableClock;

/**
 * Integration test demonstrating the enhanced rate limiting features.
 */
class EnhancedRateLimitersIntegrationTest {

  private DynamicConfigurationManager<DynamicConfiguration> mockDynamicConfig;
  private FaultTolerantRedisClusterClient mockCluster;
  private ScheduledExecutorService mockExecutor;
  private MutableClock clock;
  private ClusterLuaScript mockScript;

  @BeforeEach
  void setUp() {
    mockDynamicConfig = mock(DynamicConfigurationManager.class);
    mockCluster = mock(FaultTolerantRedisClusterClient.class);
    mockExecutor = mock(ScheduledExecutorService.class);
    mockScript = mock(ClusterLuaScript.class);
    clock = new MutableClock(0);

    final DynamicConfiguration config = mock(DynamicConfiguration.class);
    when(mockDynamicConfig.getConfiguration()).thenReturn(config);
    when(config.getLimits()).thenReturn(java.util.Map.of());
  }

  @Test
  void testSlidingWindowRateLimiterCreation() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        50, Duration.ofSeconds(1), Duration.ofMinutes(1), false
    );

    final SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(
        "test-sliding",
        () -> config,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );

    assertNotNull(limiter);
    assertEquals(RateLimiterType.SLIDING_WINDOW, limiter.enhancedConfig().type());
    assertEquals(50, limiter.config().bucketSize());
    assertEquals(Optional.of(Duration.ofMinutes(1)), limiter.enhancedConfig().windowSize());
  }

  @Test
  void testFixedWindowRateLimiterCreation() {
    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.FIXED_WINDOW,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.of(Duration.ofMinutes(5)),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );

    final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(
        "test-fixed",
        () -> config,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );

    assertNotNull(limiter);
    assertEquals(RateLimiterType.FIXED_WINDOW, limiter.enhancedConfig().type());
    assertEquals(100, limiter.config().bucketSize());
    assertEquals(Optional.of(Duration.ofMinutes(5)), limiter.enhancedConfig().windowSize());
  }

  @Test
  void testAdaptiveRateLimiterCreation() {
    final AdaptiveRateLimiterConfig adaptiveConfig = new AdaptiveRateLimiterConfig(
        1.0, 10.0, 0.1, 0.8, 0.05, Duration.ofMinutes(1)
    );

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false, adaptiveConfig
    );

    final RateLimiter baseLimiter = mock(RateLimiter.class);
    when(baseLimiter.config()).thenReturn(config.toLegacyConfig());

    final AdaptiveRateLimiter limiter = new AdaptiveRateLimiter(
        "test-adaptive",
        () -> config,
        baseLimiter,
        mockExecutor,
        clock
    );

    assertNotNull(limiter);
    assertEquals(RateLimiterType.ADAPTIVE, limiter.enhancedConfig().type());
    assertTrue(limiter.enhancedConfig().adaptiveConfig().isPresent());
    assertEquals(adaptiveConfig, limiter.enhancedConfig().adaptiveConfig().get());
  }

  @Test
  void testHierarchicalRateLimiterCreation() {
    final List<RateLimiterConfig> hierarchicalLimits = List.of(
        new RateLimiterConfig(10, Duration.ofSeconds(1), false),
        new RateLimiterConfig(100, Duration.ofSeconds(1), false),
        new RateLimiterConfig(1000, Duration.ofSeconds(1), false)
    );

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        RateLimiterType.HIERARCHICAL,
        1000,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.of(hierarchicalLimits),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );

    final List<RateLimiter> mockLimiters = List.of(
        mock(RateLimiter.class),
        mock(RateLimiter.class),
        mock(RateLimiter.class)
    );

    final HierarchicalRateLimiter limiter = new HierarchicalRateLimiter(
        "test-hierarchical",
        () -> config,
        mockLimiters,
        List.of("user", "ip", "global")
    );

    assertNotNull(limiter);
    assertEquals(RateLimiterType.HIERARCHICAL, limiter.enhancedConfig().type());
    assertEquals(3, limiter.getRateLimiters().size());
    assertEquals(3, limiter.getLimiterNames().size());
  }

  @Test
  void testRateLimitMetricsCollection() {
    final RateLimitMetrics metrics = new RateLimitMetrics("test-limiter", "token_bucket");

    // Test recording requests
    metrics.recordRequest("user1", 5, Duration.ofMillis(10));
    assertEquals(5, metrics.getTotalPermitsConsumed());
    assertEquals(1, metrics.getRequestsForKey("user1"));

    // Test recording violations
    metrics.recordViolation("user1", 3, Duration.ofSeconds(30));
    assertEquals(1, metrics.getViolationsForKey("user1"));

    // Test utilization updates
    metrics.updateUtilization(80, 100);
    assertEquals(80.0, metrics.getCurrentUtilization());
    assertEquals(80.0, metrics.getPeakUtilization());

    // Test higher utilization
    metrics.updateUtilization(95, 100);
    assertEquals(95.0, metrics.getCurrentUtilization());
    assertEquals(95.0, metrics.getPeakUtilization());
  }

  @Test
  void testRateLimitMonitoringService() {
    final RateLimitMonitoringService service = new RateLimitMonitoringService();
    final RateLimiter mockLimiter = mock(RateLimiter.class);
    when(mockLimiter.config()).thenReturn(new RateLimiterConfig(100, Duration.ofSeconds(1), false));

    // Register a rate limiter
    service.registerRateLimiter("test-limiter", mockLimiter, "token_bucket");

    // Test status retrieval
    final RateLimitMonitoringService.RateLimiterInfo info = service.getRateLimiterStatus("test-limiter");
    assertNotNull(info);
    assertEquals("test-limiter", info.name());
    assertEquals(100, info.config().bucketSize());

    // Test overall status
    final RateLimitMonitoringService.RateLimitStatus status = service.getOverallStatus();
    assertNotNull(status);
    assertEquals(1, status.rateLimiters().size());
    assertTrue(status.rateLimiters().containsKey("test-limiter"));

    // Test health check
    final RateLimitMonitoringService.HealthCheckResult health = service.performHealthCheck();
    assertNotNull(health);
    assertTrue(health.healthy()); // Should be healthy with no violations
  }

  @Test
  void testSlidingWindowBehavior() throws RateLimitExceededException {
    // Mock successful validation
    when(mockScript.execute(anyList(), anyList())).thenReturn(0L);

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        10, Duration.ofSeconds(1), Duration.ofMinutes(1), false
    );

    final SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(
        "test",
        () -> config,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );

    // Should succeed
    assertDoesNotThrow(() -> limiter.validate("key1", 5));

    // Mock rate limit exceeded
    when(mockScript.execute(anyList(), anyList())).thenReturn(3L);

    // Should throw exception
    final RateLimitExceededException exception = assertThrows(
        RateLimitExceededException.class,
        () -> limiter.validate("key1", 8)
    );

    assertTrue(exception.getRetryDuration().isPresent());
  }

  @Test
  void testAsyncOperations() {
    when(mockScript.executeAsync(anyList(), anyList()))
        .thenReturn(CompletableFuture.completedFuture(0L));

    final EnhancedRateLimiterConfig config = new EnhancedRateLimiterConfig(
        10, Duration.ofSeconds(1), Duration.ofMinutes(1), false
    );

    final SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(
        "test-async",
        () -> config,
        mockScript,
        mockCluster,
        mockExecutor,
        clock
    );

    // Test async validation
    final CompletableFuture<Void> validationResult = limiter.validateAsync("key1", 3)
        .toCompletableFuture();

    assertDoesNotThrow(() -> validationResult.get());

    // Test async permit check
    final CompletableFuture<Boolean> permitResult = limiter.hasAvailablePermitsAsync("key1", 3)
        .toCompletableFuture();

    assertDoesNotThrow(() -> assertTrue(permitResult.get()));
  }

  @Test
  void testConfigurationValidation() {
    // Valid sliding window config
    final EnhancedRateLimiterConfig validSlidingWindow = new EnhancedRateLimiterConfig(
        50, Duration.ofSeconds(1), Duration.ofMinutes(1), false
    );
    assertTrue(validSlidingWindow.hasValidWindowSize());

    // Invalid sliding window config (no window size)
    final EnhancedRateLimiterConfig invalidSlidingWindow = new EnhancedRateLimiterConfig(
        RateLimiterType.SLIDING_WINDOW,
        50,
        Duration.ofSeconds(1),
        false,
        Optional.empty(), // Missing window size
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
    assertFalse(invalidSlidingWindow.hasValidWindowSize());

    // Valid adaptive config
    final AdaptiveRateLimiterConfig adaptiveConfig = new AdaptiveRateLimiterConfig(
        1.0, 10.0, 0.1, 0.8, 0.05, Duration.ofMinutes(1)
    );
    final EnhancedRateLimiterConfig validAdaptive = new EnhancedRateLimiterConfig(
        100, Duration.ofSeconds(1), false, adaptiveConfig
    );
    assertTrue(validAdaptive.hasValidAdaptiveConfig());

    // Invalid adaptive config (missing adaptive config)
    final EnhancedRateLimiterConfig invalidAdaptive = new EnhancedRateLimiterConfig(
        RateLimiterType.ADAPTIVE,
        100,
        Duration.ofSeconds(1),
        false,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(), // Missing adaptive config
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        false,
        Optional.empty(),
        Optional.empty()
    );
    assertFalse(invalidAdaptive.hasValidAdaptiveConfig());
  }
}