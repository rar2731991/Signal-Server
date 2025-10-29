/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;
import org.whispersystems.textsecuregcm.util.ResilienceUtil;
import org.whispersystems.textsecuregcm.util.Util;

/**
 * An adaptive rate limiter that adjusts its limits based on system metrics.
 * This rate limiter monitors system load and dynamically adjusts the rate limits
 * to protect the system during high load while maximizing throughput during low load.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private final String name;
  private final Supplier<RateLimiterConfig> configResolver;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final SystemMetrics systemMetrics;
  private final Counter limitExceededCounter;
  private final Gauge systemLoadGauge;
  private final Clock clock;

  private static final String RETRY_NAME = ResilienceUtil.name(AdaptiveRateLimiter.class);

  public AdaptiveRateLimiter(
      final String name,
      final Supplier<RateLimiterConfig> configResolver,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService retryExecutor,
      final SystemMetrics systemMetrics,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.configResolver = requireNonNull(configResolver);
    this.validateScript = requireNonNull(validateScript);
    this.cluster = requireNonNull(cluster);
    this.retryExecutor = requireNonNull(retryExecutor);
    this.systemMetrics = requireNonNull(systemMetrics);
    this.clock = requireNonNull(clock);
    this.limitExceededCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "exceeded"), "rateLimiterName", name);
    this.systemLoadGauge = Gauge.builder(MetricsUtil.name(getClass(), "systemLoad"), this, AdaptiveRateLimiter::getCurrentSystemLoad)
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final RateLimiterConfig config = config();
    try {
      final long deficitAmount = executeValidateScript(config, key, amount, true);
      if (deficitAmount > 0) {
        limitExceededCounter.increment();
        final Duration retryAfter = calculateRetryAfter(config, deficitAmount);
        throw new RateLimitExceededException(retryAfter);
      }
    } catch (final Exception e) {
      if (e instanceof RateLimitExceededException rateLimitExceededException) {
        throw rateLimitExceededException;
      }

      if (!config.failOpen()) {
        throw e;
      }
    }
  }

  @Override
  public CompletionStage<Void> validateAsync(final String key, final int amount) {
    final RateLimiterConfig config = config();

    return executeValidateScriptAsync(config, key, amount, true)
        .thenCompose(deficitAmount -> {
          if (deficitAmount == 0) {
            return CompletableFuture.completedFuture((Void) null);
          }
          limitExceededCounter.increment();
          final Duration retryAfter = calculateRetryAfter(config, deficitAmount);
          return CompletableFuture.failedFuture(new RateLimitExceededException(retryAfter));
        })
        .exceptionally(throwable -> {
          if (ExceptionUtils.unwrap(throwable) instanceof RateLimitExceededException rateLimitExceededException) {
            throw ExceptionUtils.wrap(rateLimitExceededException);
          }

          if (config.failOpen()) {
            return null;
          }

          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public boolean hasAvailablePermits(final String key, final int permits) {
    final RateLimiterConfig config = config();
    try {
      final long deficitAmount = executeValidateScript(config, key, permits, false);
      return deficitAmount == 0;
    } catch (final Exception e) {
      if (config.failOpen()) {
        return true;
      } else {
        throw e;
      }
    }
  }

  @Override
  public CompletionStage<Boolean> hasAvailablePermitsAsync(final String key, final int amount) {
    final RateLimiterConfig config = config();
    return executeValidateScriptAsync(config, key, amount, false)
        .thenApply(deficitAmount -> deficitAmount == 0)
        .exceptionally(throwable -> {
          if (config.failOpen()) {
            return true;
          }
          throw ExceptionUtils.wrap(throwable);
        });
  }

  @Override
  public void clear(final String key) {
    ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeRunnable(() -> cluster.useCluster(connection -> {
          connection.sync().del(adaptiveBucketKey(name, key));
          connection.sync().del(adaptiveMetricsKey(name, key));
        }));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> cluster.withCluster(connection -> {
          return connection.async().del(adaptiveBucketKey(name, key), adaptiveMetricsKey(name, key))
              .thenRun(Util.NOOP);
        }));
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get();
  }

  private long executeValidateScript(final RateLimiterConfig config, final String key, final int amount, final boolean applyChanges) {
    final double systemLoad = calculateSystemLoad();
    final List<String> keys = List.of(adaptiveBucketKey(name, key), adaptiveMetricsKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),
        String.valueOf(config.leakRatePerMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges),
        String.valueOf(systemLoad),
        String.valueOf(config.getAdaptiveThresholdMultiplier())
    );
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(final RateLimiterConfig config, final String key, final int amount, final boolean applyChanges) {
    final double systemLoad = calculateSystemLoad();
    final List<String> keys = List.of(adaptiveBucketKey(name, key), adaptiveMetricsKey(name, key));
    final List<String> arguments = List.of(
        String.valueOf(config.bucketSize()),
        String.valueOf(config.leakRatePerMillis()),
        String.valueOf(clock.millis()),
        String.valueOf(amount),
        String.valueOf(applyChanges),
        String.valueOf(systemLoad),
        String.valueOf(config.getAdaptiveThresholdMultiplier())
    );
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private double calculateSystemLoad() {
    // Combine multiple metrics to get an overall system load score
    final double cpuLoad = systemMetrics.getCpuUtilization();
    final double memoryLoad = systemMetrics.getMemoryUtilization();
    final double errorRate = systemMetrics.getErrorRate();
    final double responseTime = Math.min(1.0, systemMetrics.getAverageResponseTime() / 1000.0); // Normalize to 0-1

    // Weighted combination of metrics
    return (cpuLoad * 0.4) + (memoryLoad * 0.3) + (errorRate * 0.2) + (responseTime * 0.1);
  }

  private Duration calculateRetryAfter(final RateLimiterConfig config, final long deficitAmount) {
    // Calculate retry time based on current system load and deficit
    final double systemLoad = calculateSystemLoad();
    final double baseRetryMs = (double) deficitAmount / config.leakRatePerMillis();
    
    // Increase retry time during high load to reduce pressure
    final double loadMultiplier = systemLoad > 0.7 ? 2.0 : (systemLoad > 0.5 ? 1.5 : 1.0);
    final long retryAfterMs = Math.max(1000, (long) (baseRetryMs * loadMultiplier));
    
    return Duration.ofMillis(retryAfterMs);
  }

  private double getCurrentSystemLoad() {
    return calculateSystemLoad();
  }

  private static String adaptiveBucketKey(final String name, final String key) {
    return "adaptive_bucket::" + name + "::" + key;
  }

  private static String adaptiveMetricsKey(final String name, final String key) {
    return "adaptive_metrics::" + name + "::" + key;
  }
}