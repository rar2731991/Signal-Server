-- Adaptive rate limiter that adjusts limits based on system metrics
-- This script combines token bucket logic with dynamic limit adjustment

local bucketKey = KEYS[1]
local metricsKey = KEYS[2]

local baseBucketSize = tonumber(ARGV[1])
local baseLeakRatePerMillis = tonumber(ARGV[2])
local currentTimeMillis = tonumber(ARGV[3])
local requestedAmount = tonumber(ARGV[4])
local useTokens = ARGV[5] and string.lower(ARGV[5]) == "true"
local systemLoad = tonumber(ARGV[6]) or 0.0  -- System load factor (0.0 to 1.0+)
local adaptiveMultiplier = tonumber(ARGV[7]) or 1.5  -- Threshold multiplier

local SIZE_FIELD = "s"
local TIME_FIELD = "t"
local LOAD_FIELD = "l"
local LOAD_TIME_FIELD = "lt"

-- Calculate adaptive limits based on system load
local loadFactor = 1.0
if systemLoad > 0.7 then
    -- High load: reduce limits
    loadFactor = 0.5
elseif systemLoad > 0.5 then
    -- Medium load: slightly reduce limits
    loadFactor = 0.75
elseif systemLoad < 0.3 then
    -- Low load: increase limits
    loadFactor = adaptiveMultiplier
end

local adaptiveBucketSize = math.floor(baseBucketSize * loadFactor)
local adaptiveLeakRate = baseLeakRatePerMillis * loadFactor

-- Store system metrics for monitoring
redis.call("HSET", metricsKey, LOAD_FIELD, systemLoad, LOAD_TIME_FIELD, currentTimeMillis)
redis.call("EXPIRE", metricsKey, 300)  -- Keep metrics for 5 minutes

-- Get current bucket state
local tokensRemainingStr, lastUpdateTimeMillisStr = unpack(redis.call("HMGET", bucketKey, SIZE_FIELD, TIME_FIELD))
local tokensRemaining, lastUpdateTimeMillis

if tokensRemainingStr and lastUpdateTimeMillisStr then
    tokensRemaining = tonumber(tokensRemainingStr)
    lastUpdateTimeMillis = tonumber(lastUpdateTimeMillisStr)
else
    tokensRemaining = adaptiveBucketSize
    lastUpdateTimeMillis = currentTimeMillis
end

-- Calculate tokens to add based on elapsed time
local elapsedTime = currentTimeMillis - lastUpdateTimeMillis
local availableAmount = math.min(
    adaptiveBucketSize,
    math.floor(tokensRemaining + (elapsedTime * adaptiveLeakRate))
)

-- Check if we have enough tokens
if availableAmount >= requestedAmount then
    if useTokens then
        tokensRemaining = availableAmount - requestedAmount
        lastUpdateTimeMillis = currentTimeMillis
        
        local tokensUsed = adaptiveBucketSize - tokensRemaining
        if tokensUsed > 0 then
            local ttlMillis = math.ceil(tokensUsed / adaptiveLeakRate)
            redis.call("HSET", bucketKey, SIZE_FIELD, tokensRemaining, TIME_FIELD, lastUpdateTimeMillis)
            redis.call("PEXPIRE", bucketKey, ttlMillis)
        else
            redis.call("DEL", bucketKey)
        end
    end
    return 0
else
    return requestedAmount - availableAmount
end