# Signal Server Rate Limiting Improvements

## Overview

This document describes the comprehensive improvements made to the Signal Server's rate limiting system. The enhancements provide more sophisticated rate limiting strategies, better observability, and improved operational capabilities while maintaining backward compatibility with the existing system.

## New Features

### 1. Enhanced Metrics and Monitoring (`RateLimitingMetrics`)

**Purpose**: Comprehensive monitoring and observability for rate limiting operations.

**Key Features**:
- Global and per-rate-limiter metrics
- Validation request/failure tracking
- Redis operation performance monitoring
- Suspicious pattern detection
- Active key tracking
- Retry-after duration distribution

**Usage**:
```java
RateLimitingMetrics metrics = new RateLimitingMetrics();
RateLimitingMetrics.RateLimiterMetrics limiterMetrics = metrics.forRateLimiter("messages");

// Metrics are automatically recorded by rate limiters
// View metrics in your monitoring system (Micrometer/Prometheus)
```

### 2. Sliding Window Rate Limiting (`SlidingWindowRateLimiter`)

**Purpose**: More accurate rate limiting using sliding time windows instead of token buckets.

**Key Features**:
- Precise request counting within time windows
- Better burst protection
- Configurable window duration and max requests
- Redis sorted set implementation for efficiency

**Usage**:
```java
SlidingWindowRateLimiterConfig config = new SlidingWindowRateLimiterConfig(
    100,                    // max requests
    Duration.ofMinutes(1),  // window duration
    false                   // fail open
);

SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(
    "api_calls", 
    () -> config, 
    slidingWindowScript, 
    redisCluster, 
    executor, 
    clock, 
    metrics
);

limiter.validate("user123", 5); // Request 5 permits
```

### 3. Hierarchical Rate Limiting (`HierarchicalRateLimiter`)

**Purpose**: Multi-level rate limiting (e.g., per-user, per-IP, global limits).

**Key Features**:
- Multiple rate limiting levels
- Configurable key extraction strategies
- Fail-fast on any level violation
- Shortest retry duration selection

**Usage**:
```java
List<RateLimiterLevel> levels = List.of(
    new RateLimiterLevel("user", userLimiter, KeyExtractors.userId()),
    new RateLimiterLevel("ip", ipLimiter, KeyExtractors.ipAddress()),
    new RateLimiterLevel("global", globalLimiter, KeyExtractors.constant("global"))
);

HierarchicalRateLimiter limiter = new HierarchicalRateLimiter(levels, metrics);
limiter.validate("user123::192.168.1.1", 1); // Checks all levels
```

### 4. Adaptive Rate Limiting (`AdaptiveRateLimiter`)

**Purpose**: Dynamic rate limit adjustment based on system load and performance.

**Key Features**:
- Automatic adaptation to system load
- JVM-based load monitoring
- Configurable adaptation parameters
- Smooth transitions between load levels

**Usage**:
```java
AdaptiveRateLimiterConfig config = AdaptiveRateLimiterConfig.defaultConfig();
SystemLoadMonitor loadMonitor = new JvmSystemLoadMonitor();

AdaptiveRateLimiter limiter = new AdaptiveRateLimiter(
    "adaptive_messages",
    baseRateLimiter,
    loadMonitor,
    config,
    metrics
);

// Rate limits automatically adjust based on system load
limiter.validate("user123", 1);
```

### 5. Configuration Validation (`RateLimiterConfigValidator`)

**Purpose**: Comprehensive validation of rate limiter configurations.

**Key Features**:
- Configuration correctness validation
- Performance impact warnings
- Resource usage estimation
- Naming convention enforcement
- Compatibility checking

**Usage**:
```java
RateLimiterConfig config = new RateLimiterConfig(100, Duration.ofSeconds(1), false);
ValidationResult result = RateLimiterConfigValidator.validate(config);

if (!result.isValid()) {
    throw new IllegalArgumentException(result.getErrorSummary());
}

if (result.hasWarnings()) {
    logger.warn("Configuration warnings: {}", result.getWarningSummary());
}
```

### 6. Enhanced Rate Limiter Factory (`EnhancedRateLimiterFactory`)

**Purpose**: Centralized factory for creating various types of rate limiters.

**Key Features**:
- Support for all rate limiter types
- Automatic configuration validation
- Pre-configured common patterns
- Composite rate limiter creation

**Usage**:
```java
EnhancedRateLimiterFactory factory = new EnhancedRateLimiterFactory(
    dynamicConfigManager, redisCluster, executor, clock
);

// Create different types of rate limiters
RateLimiter tokenBucket = factory.createTokenBucketRateLimiter(name, configSupplier);
RateLimiter slidingWindow = factory.createSlidingWindowRateLimiter(name, configSupplier);
RateLimiter hierarchical = factory.createHierarchicalRateLimiter(name, levels);
RateLimiter adaptive = factory.createAdaptiveRateLimiter(name, baseRateLimiter, config);

// Pre-configured patterns
RateLimiter userWithIpFallback = factory.createUserWithIpFallbackRateLimiter(
    name, userConfig, ipConfig
);
RateLimiter burstProtected = factory.createBurstProtectedRateLimiter(
    name, sustainedConfig, burstConfig
);
```

## Integration with Existing System

### Backward Compatibility

All improvements are designed to be backward compatible with the existing `DynamicRateLimiter` and `RateLimiters` classes. Existing rate limiters will continue to work without modification.

### Migration Path

1. **Phase 1**: Deploy new classes alongside existing ones
2. **Phase 2**: Gradually migrate specific rate limiters to new implementations
3. **Phase 3**: Add enhanced monitoring and alerting
4. **Phase 4**: Implement adaptive and hierarchical rate limiting for critical endpoints

### Configuration Updates

The existing dynamic configuration system can be extended to support new rate limiter types:

```yaml
limits:
  # Existing token bucket configs (unchanged)
  messages:
    bucketSize: 60
    permitRegenerationDuration: PT1S
    failOpen: true
  
  # New sliding window configs
  slidingWindow:
    apiCalls:
      maxRequests: 1000
      windowDuration: PT1M
      failOpen: false
  
  # Adaptive configs
  adaptive:
    criticalEndpoints:
      adaptationInterval: PT30S
      adaptationStepSize: 1.2
      minAdaptationFactor: 0.1
      maxAdaptationFactor: 2.0
```

## Performance Considerations

### Memory Usage

- **Token Bucket**: ~100 bytes per active key in Redis
- **Sliding Window**: ~200-500 bytes per active key (depends on request frequency)
- **Hierarchical**: Sum of all levels
- **Adaptive**: Minimal overhead (just adaptation state)

### Redis Operations

- **Token Bucket**: 1 Lua script execution per validation
- **Sliding Window**: 1 Lua script execution + periodic cleanup
- **Hierarchical**: N operations (where N = number of levels)
- **Adaptive**: Same as base rate limiter

### CPU Impact

All new rate limiters have minimal CPU overhead. The adaptive rate limiter adds ~1ms for load monitoring every 30 seconds by default.

## Monitoring and Alerting

### Key Metrics to Monitor

1. **Rate Limit Hit Rate**: `rate.limiting.metrics.validation.failures.total`
2. **Validation Latency**: `rate.limiting.metrics.validation.latency`
3. **Redis Failures**: `rate.limiting.metrics.redis.failures.total`
4. **Fail-Open Activations**: `rate.limiting.metrics.failopen.activations.total`
5. **Active Keys**: `rate.limiting.metrics.keys.active`
6. **Adaptation Factor**: `adaptive.rate.limiter.adaptation.factor`

### Recommended Alerts

```yaml
alerts:
  - name: HighRateLimitFailureRate
    condition: rate(rate_limiting_metrics_validation_failures_total[5m]) > 100
    severity: warning
    
  - name: RateLimitingRedisFailures
    condition: rate(rate_limiting_metrics_redis_failures_total[1m]) > 0
    severity: critical
    
  - name: HighRateLimitingLatency
    condition: histogram_quantile(0.95, rate_limiting_metrics_validation_latency[5m]) > 10ms
    severity: warning
    
  - name: AdaptiveRateLimiterCriticalLoad
    condition: adaptive_rate_limiter_adaptation_factor < 0.2
    severity: warning
```

## Testing

### Unit Tests

Comprehensive unit tests are provided for all new components:

- `SlidingWindowRateLimiterTest`: Tests sliding window functionality
- `HierarchicalRateLimiterTest`: Tests multi-level rate limiting
- `AdaptiveRateLimiterTest`: Tests adaptive behavior
- `RateLimitingMetricsTest`: Tests metrics collection
- `RateLimiterConfigValidatorTest`: Tests configuration validation

### Integration Tests

Integration tests should be added to verify:

1. Redis cluster behavior under load
2. Configuration changes in live environment
3. Failover scenarios
4. Performance under various load patterns

### Load Testing

Recommended load testing scenarios:

1. **Baseline**: Compare new rate limiters with existing `DynamicRateLimiter`
2. **Burst Protection**: Test sliding window vs token bucket under burst traffic
3. **Hierarchical Scaling**: Test performance with multiple levels
4. **Adaptive Behavior**: Test adaptation under varying system load

## Security Considerations

### Rate Limit Bypass Prevention

1. **Key Validation**: All key extractors validate input format
2. **Configuration Limits**: Maximum bucket sizes and rates are enforced
3. **Redis Security**: Use Redis AUTH and network isolation
4. **Monitoring**: Alert on suspicious patterns and bypass attempts

### DDoS Protection

The new rate limiting system provides enhanced DDoS protection through:

1. **Hierarchical Limiting**: Multiple layers of protection
2. **Adaptive Behavior**: Automatic tightening under attack
3. **Burst Detection**: Sliding window catches burst attacks
4. **Real-time Monitoring**: Immediate visibility into attack patterns

## Operational Procedures

### Deployment

1. Deploy new classes with feature flags disabled
2. Enable enhanced monitoring
3. Gradually enable new rate limiters for non-critical endpoints
4. Monitor performance and adjust configurations
5. Roll out to critical endpoints

### Configuration Management

1. Use configuration validation before deployment
2. Test configuration changes in staging environment
3. Monitor metrics after configuration changes
4. Keep rollback configurations ready

### Troubleshooting

Common issues and solutions:

1. **High Redis Latency**: Check Redis cluster health, consider sharding
2. **Memory Usage**: Monitor active keys, implement key expiration
3. **False Positives**: Adjust rate limits, check key extraction logic
4. **Adaptive Oscillation**: Tune adaptation parameters

## Future Enhancements

### Planned Features

1. **Machine Learning Integration**: ML-based anomaly detection
2. **Geographic Rate Limiting**: Location-based rate limiting
3. **Content-Aware Limiting**: Different limits based on message content
4. **Distributed Rate Limiting**: Cross-datacenter rate limiting
5. **Rate Limit Quotas**: User-specific quota management

### Performance Optimizations

1. **Local Caching**: Cache rate limit state for frequently accessed keys
2. **Batch Operations**: Batch multiple rate limit checks
3. **Predictive Scaling**: Preemptive rate limit adjustment
4. **Hardware Acceleration**: GPU-based rate limiting for extreme scale

## Conclusion

The enhanced rate limiting system provides Signal Server with enterprise-grade rate limiting capabilities while maintaining the simplicity and reliability of the existing system. The modular design allows for gradual adoption and easy customization for specific use cases.

For questions or support, please refer to the comprehensive test suite and inline documentation in the source code.