/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.textsecuregcm.limits;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.textsecuregcm.controllers.RateLimitExceededException;
import org.whispersystems.textsecuregcm.limits.EnhancedRateLimiterConfig.AdaptiveRateLimitConfig;
import org.whispersystems.textsecuregcm.metrics.MetricsUtil;
import org.whispersystems.textsecuregcm.redis.ClusterLuaScript;
import org.whispersystems.textsecuregcm.redis.FaultTolerantRedisClusterClient;
import org.whispersystems.textsecuregcm.util.ExceptionUtils;
import org.whispersystems.textsecuregcm.util.ResilienceUtil;
import org.whispersystems.textsecuregcm.util.Util;

/**
 * An adaptive rate limiter that dynamically adjusts rate limits based on system load.
 * When system load is high, it tightens rate limits to protect the system.
 * When system load is low, it relaxes rate limits to allow more throughput.
 */
public class AdaptiveRateLimiter implements RateLimiter {

  private static final Logger logger = LoggerFactory.getLogger(AdaptiveRateLimiter.class);

  private final String name;
  private final Supplier<EnhancedRateLimiterConfig> configResolver;
  private final SystemLoadMonitor loadMonitor;
  private final ClusterLuaScript validateScript;
  private final FaultTolerantRedisClusterClient cluster;
  private final ScheduledExecutorService retryExecutor;
  private final Counter limitExceededCounter;
  private final Gauge currentLoadGauge;
  private final Gauge adjustedBucketSizeGauge;
  private final Clock clock;
  private final ObjectMapper objectMapper;

  private static final String RETRY_NAME = ResilienceUtil.name(AdaptiveRateLimiter.class);

  public AdaptiveRateLimiter(
      final String name,
      final Supplier<EnhancedRateLimiterConfig> configResolver,
      final SystemLoadMonitor loadMonitor,
      final ClusterLuaScript validateScript,
      final FaultTolerantRedisClusterClient cluster,
      final ScheduledExecutorService retryExecutor,
      final Clock clock) {
    this.name = requireNonNull(name);
    this.configResolver = requireNonNull(configResolver);
    this.loadMonitor = requireNonNull(loadMonitor);
    this.validateScript = requireNonNull(validateScript);
    this.cluster = requireNonNull(cluster);
    this.retryExecutor = requireNonNull(retryExecutor);
    this.clock = requireNonNull(clock);
    this.objectMapper = new ObjectMapper();
    
    this.limitExceededCounter = Metrics.counter(
        MetricsUtil.name(getClass(), "exceeded"), 
        "rateLimiterName", name,
        "algorithm", "ADAPTIVE"
    );
    
    this.currentLoadGauge = Gauge.builder(MetricsUtil.name(getClass(), "currentLoad"))
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry, this, AdaptiveRateLimiter::getCurrentSystemLoad);
    
    this.adjustedBucketSizeGauge = Gauge.builder(MetricsUtil.name(getClass(), "adjustedBucketSize"))
        .tag("rateLimiterName", name)
        .register(Metrics.globalRegistry, this, AdaptiveRateLimiter::getLastAdjustedBucketSize);
  }

  @Override
  public void validate(final String key, final int amount) throws RateLimitExceededException {
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.ADAPTIVE) {
      throw new IllegalStateException("AdaptiveRateLimiter requires ADAPTIVE algorithm");
    }

    try {
      final long deficitAmount = executeValidateScript(config, key, amount, true);
      if (deficitAmount > 0) {
        limitExceededCounter.increment();
        
        // Calculate retry after based on current system load and deficit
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
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.ADAPTIVE) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("AdaptiveRateLimiter requires ADAPTIVE algorithm"));
    }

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
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.ADAPTIVE) {
      throw new IllegalStateException("AdaptiveRateLimiter requires ADAPTIVE algorithm");
    }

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
    final EnhancedRateLimiterConfig config = configResolver.get();
    
    if (config.algorithm() != RateLimitAlgorithm.ADAPTIVE) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("AdaptiveRateLimiter requires ADAPTIVE algorithm"));
    }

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
          connection.sync().del(bucketName(name, key));
          connection.sync().del(adaptiveDataName(name, key));
        }));
  }

  @Override
  public CompletionStage<Void> clearAsync(final String key) {
    return ResilienceUtil.getGeneralRedisRetry(RETRY_NAME)
        .executeCompletionStage(retryExecutor, () -> 
            cluster.withCluster(connection -> {
              return connection.async().del(bucketName(name, key))
                  .thenCompose(ignored -> connection.async().del(adaptiveDataName(name, key)))
                  .thenRun(Util.NOOP);
            }));
  }

  @Override
  public RateLimiterConfig config() {
    return configResolver.get().toLegacyConfig();
  }

  /**
   * Gets the enhanced configuration for this rate limiter.
   */
  public EnhancedRateLimiterConfig enhancedConfig() {
    return configResolver.get();
  }

  private long executeValidateScript(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    
    final AdaptiveRateLimitConfig adaptiveConfig = config.adaptiveConfig().orElseThrow(
        () -> new IllegalStateException("Adaptive config must be provided for adaptive algorithm"));
    
    final Map<String, Object> additionalConfig = createAdditionalConfig(adaptiveConfig);
    final String additionalConfigJson = serializeConfig(additionalConfig);
    
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        "ADAPTIVE",                                    // ARGV[1] - algorithm
        String.valueOf(config.bucketSize()),           // ARGV[2] - base bucket size
        String.valueOf(config.leakRatePerMillis()),    // ARGV[3] - refill rate per millis
        String.valueOf(clock.millis()),                // ARGV[4] - current timestamp
        String.valueOf(amount),                        // ARGV[5] - requested amount
        String.valueOf(applyChanges),                  // ARGV[6] - whether to consume
        additionalConfigJson                           // ARGV[7] - additional config
    );
    
    return (Long) validateScript.execute(keys, arguments);
  }

  private CompletionStage<Long> executeValidateScriptAsync(
      final EnhancedRateLimiterConfig config, 
      final String key, 
      final int amount, 
      final boolean applyChanges) {
    
    final AdaptiveRateLimitConfig adaptiveConfig = config.adaptiveConfig().orElseThrow(
        () -> new IllegalStateException("Adaptive config must be provided for adaptive algorithm"));
    
    final Map<String, Object> additionalConfig = createAdditionalConfig(adaptiveConfig);
    final String additionalConfigJson = serializeConfig(additionalConfig);
    
    final List<String> keys = List.of(bucketName(name, key));
    final List<String> arguments = List.of(
        "ADAPTIVE",                                    // ARGV[1] - algorithm
        String.valueOf(config.bucketSize()),           // ARGV[2] - base bucket size
        String.valueOf(config.leakRatePerMillis()),    // ARGV[3] - refill rate per millis
        String.valueOf(clock.millis()),                // ARGV[4] - current timestamp
        String.valueOf(amount),                        // ARGV[5] - requested amount
        String.valueOf(applyChanges),                  // ARGV[6] - whether to consume
        additionalConfigJson                           // ARGV[7] - additional config
    );
    
    return validateScript.executeAsync(keys, arguments).thenApply(o -> (Long) o);
  }

  private Map<String, Object> createAdditionalConfig(final AdaptiveRateLimitConfig adaptiveConfig) {
    final double currentLoad = loadMonitor.getCurrentLoad();
    
    final Map<String, Object> config = new HashMap<>();
    config.put("currentLoad", currentLoad);
    config.put("loadThresholdHigh", adaptiveConfig.loadThresholdHigh());
    config.put("loadThresholdLow", adaptiveConfig.loadThresholdLow());
    config.put("adjustmentFactor", adaptiveConfig.adjustmentFactor());
    config.put("minBucketSize", adaptiveConfig.minBucketSize());
    config.put("maxBucketSize", adaptiveConfig.maxBucketSize());
    config.put("adjustmentInterval", adaptiveConfig.adjustmentInterval().toMillis());
    
    return config;
  }

  private String serializeConfig(final Map<String, Object> config) {
    try {
      return objectMapper.writeValueAsString(config);
    } catch (JsonProcessingException e) {
      logger.warn("Failed to serialize adaptive config, using empty config", e);
      return "{}";
    }
  }

  private Duration calculateRetryAfter(final EnhancedRateLimiterConfig config, final long deficitAmount) {
    final double currentLoad = loadMonitor.getCurrentLoad();
    final double baseRetryMs = (double) deficitAmount / config.leakRatePerMillis();
    
    // Increase retry time when system load is high
    final double loadMultiplier = 1.0 + currentLoad;
    final long retryAfterMs = (long) (baseRetryMs * loadMultiplier);
    
    return Duration.ofMillis(Math.max(1000, retryAfterMs)); // Minimum 1 second retry
  }

  private double getCurrentSystemLoad() {
    return loadMonitor.getCurrentLoad();
  }

  private double getLastAdjustedBucketSize() {
    // This would require querying Redis for the last adjusted bucket size
    // For now, return the base bucket size
    return configResolver.get().bucketSize();
  }

  private static String bucketName(final String name, final String key) {
    return "adaptive_bucket::" + name + "::" + key;
  }

  private static String adaptiveDataName(final String name, final String key) {
    return "adaptive_data::" + name + "::" + key;
  }
}