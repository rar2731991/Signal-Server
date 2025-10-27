-- Enhanced Rate Limiter Implementation
-- This script supports multiple rate limiting algorithms and advanced features.
-- It extends the original token bucket implementation with sliding window and adaptive capabilities.
--
-- Arguments:
-- KEYS[1] - The rate limiter key (bucket identifier)
-- ARGV[1] - Algorithm type ("TOKEN_BUCKET", "SLIDING_WINDOW", "ADAPTIVE", "FIXED_WINDOW")
-- ARGV[2] - Bucket size / max requests
-- ARGV[3] - Refill rate per millisecond / window size in milliseconds
-- ARGV[4] - Current timestamp in milliseconds
-- ARGV[5] - Requested amount
-- ARGV[6] - Whether to consume tokens ("true" or "false")
-- ARGV[7] - Additional config (JSON string for algorithm-specific parameters)
--
-- Returns:
-- 0 if the request is allowed
-- Positive number indicating deficit/overage

local bucketId = KEYS[1]
local algorithm = ARGV[1]
local bucketSize = tonumber(ARGV[2])
local rateOrWindow = tonumber(ARGV[3])
local currentTimeMillis = tonumber(ARGV[4])
local requestedAmount = tonumber(ARGV[5])
local useTokens = ARGV[6] and string.lower(ARGV[6]) == "true"
local additionalConfig = ARGV[7] or "{}"

-- Helper function to parse JSON (simple implementation)
local function parseConfig(configStr)
    local config = {}
    -- Simple JSON parsing for basic key-value pairs
    for key, value in string.gmatch(configStr, '"([^"]+)":([^,}]+)') do
        local numValue = tonumber(value)
        if numValue then
            config[key] = numValue
        else
            config[key] = string.gsub(value, '"', '')
        end
    end
    return config
end

local config = parseConfig(additionalConfig)

-- TOKEN_BUCKET Algorithm (Enhanced version of original)
if algorithm == "TOKEN_BUCKET" then
    local SIZE_FIELD = "s"
    local TIME_FIELD = "t"
    local BURST_FIELD = "b"
    
    local tokensRemaining
    local lastUpdateTimeMillis
    local burstCapacity = config.burstCapacity or bucketSize
    
    local tokensRemainingStr, lastUpdateTimeMillisStr, burstUsedStr = 
        unpack(redis.call("HMGET", bucketId, SIZE_FIELD, TIME_FIELD, BURST_FIELD))
    
    if tokensRemainingStr and lastUpdateTimeMillisStr then
        tokensRemaining = tonumber(tokensRemainingStr)
        lastUpdateTimeMillis = tonumber(lastUpdateTimeMillisStr)
    else
        tokensRemaining = bucketSize
        lastUpdateTimeMillis = currentTimeMillis
    end
    
    local elapsedTime = currentTimeMillis - lastUpdateTimeMillis
    local refillRatePerMillis = rateOrWindow
    local availableAmount = math.min(
        burstCapacity,
        math.floor(tokensRemaining + (elapsedTime * refillRatePerMillis))
    )
    
    if availableAmount >= requestedAmount then
        if useTokens then
            tokensRemaining = availableAmount - requestedAmount
            lastUpdateTimeMillis = currentTimeMillis
            
            local tokensUsed = burstCapacity - tokensRemaining
            if tokensUsed > 0 then
                local ttlMillis = math.ceil(tokensUsed / refillRatePerMillis)
                redis.call("HSET", bucketId, SIZE_FIELD, tokensRemaining, TIME_FIELD, lastUpdateTimeMillis)
                redis.call("PEXPIRE", bucketId, ttlMillis)
            else
                redis.call("DEL", bucketId)
            end
        end
        return 0
    else
        return requestedAmount - availableAmount
    end

-- SLIDING_WINDOW Algorithm
elseif algorithm == "SLIDING_WINDOW" then
    local maxRequests = bucketSize
    local windowSizeMs = rateOrWindow
    local windowPrecision = config.windowPrecision or 10
    
    local windowStart = currentTimeMillis - windowSizeMs
    local subWindowSize = windowSizeMs / windowPrecision
    
    -- Clean up old entries
    redis.call("ZREMRANGEBYSCORE", bucketId, "-inf", windowStart)
    
    -- Count current requests
    local currentCount = redis.call("ZCARD", bucketId)
    local availableCapacity = maxRequests - currentCount
    
    if availableCapacity >= requestedAmount then
        if useTokens then
            local subWindowIndex = math.floor((currentTimeMillis - windowStart) / subWindowSize)
            local subWindowTimestamp = windowStart + (subWindowIndex * subWindowSize)
            
            for i = 1, requestedAmount do
                local score = subWindowTimestamp + (i - 1) * 0.001
                redis.call("ZADD", bucketId, score, currentTimeMillis .. ":" .. i)
            end
            
            redis.call("PEXPIRE", bucketId, windowSizeMs + 1000)
        end
        return 0
    else
        return requestedAmount - availableCapacity
    end

-- ADAPTIVE Algorithm
elseif algorithm == "ADAPTIVE" then
    local LOAD_FIELD = "load"
    local ADJUSTED_SIZE_FIELD = "adj_size"
    local LAST_ADJUSTMENT_FIELD = "last_adj"
    
    local currentLoad = config.currentLoad or 0.5
    local loadThresholdHigh = config.loadThresholdHigh or 0.8
    local loadThresholdLow = config.loadThresholdLow or 0.3
    local adjustmentFactor = config.adjustmentFactor or 0.5
    local minBucketSize = config.minBucketSize or 1
    local maxBucketSize = config.maxBucketSize or bucketSize * 2
    local adjustmentInterval = config.adjustmentInterval or 60000 -- 1 minute
    
    local adjustedSizeStr, lastAdjustmentStr = 
        unpack(redis.call("HMGET", bucketId .. ":adaptive", ADJUSTED_SIZE_FIELD, LAST_ADJUSTMENT_FIELD))
    
    local adjustedBucketSize = tonumber(adjustedSizeStr) or bucketSize
    local lastAdjustment = tonumber(lastAdjustmentStr) or 0
    
    -- Check if we need to adjust the bucket size
    if currentTimeMillis - lastAdjustment > adjustmentInterval then
        if currentLoad > loadThresholdHigh then
            -- High load: reduce bucket size
            adjustedBucketSize = math.max(minBucketSize, 
                math.floor(adjustedBucketSize * (1 - adjustmentFactor)))
        elseif currentLoad < loadThresholdLow then
            -- Low load: increase bucket size
            adjustedBucketSize = math.min(maxBucketSize, 
                math.floor(adjustedBucketSize * (1 + adjustmentFactor)))
        end
        
        redis.call("HSET", bucketId .. ":adaptive", 
            ADJUSTED_SIZE_FIELD, adjustedBucketSize,
            LAST_ADJUSTMENT_FIELD, currentTimeMillis,
            LOAD_FIELD, currentLoad)
        redis.call("PEXPIRE", bucketId .. ":adaptive", adjustmentInterval * 2)
    end
    
    -- Use token bucket algorithm with adjusted size
    local SIZE_FIELD = "s"
    local TIME_FIELD = "t"
    
    local tokensRemaining
    local lastUpdateTimeMillis
    
    local tokensRemainingStr, lastUpdateTimeMillisStr = 
        unpack(redis.call("HMGET", bucketId, SIZE_FIELD, TIME_FIELD))
    
    if tokensRemainingStr and lastUpdateTimeMillisStr then
        tokensRemaining = tonumber(tokensRemainingStr)
        lastUpdateTimeMillis = tonumber(lastUpdateTimeMillisStr)
    else
        tokensRemaining = adjustedBucketSize
        lastUpdateTimeMillis = currentTimeMillis
    end
    
    local elapsedTime = currentTimeMillis - lastUpdateTimeMillis
    local refillRatePerMillis = rateOrWindow
    local availableAmount = math.min(
        adjustedBucketSize,
        math.floor(tokensRemaining + (elapsedTime * refillRatePerMillis))
    )
    
    if availableAmount >= requestedAmount then
        if useTokens then
            tokensRemaining = availableAmount - requestedAmount
            lastUpdateTimeMillis = currentTimeMillis
            
            local tokensUsed = adjustedBucketSize - tokensRemaining
            if tokensUsed > 0 then
                local ttlMillis = math.ceil(tokensUsed / refillRatePerMillis)
                redis.call("HSET", bucketId, SIZE_FIELD, tokensRemaining, TIME_FIELD, lastUpdateTimeMillis)
                redis.call("PEXPIRE", bucketId, ttlMillis)
            else
                redis.call("DEL", bucketId)
            end
        end
        return 0
    else
        return requestedAmount - availableAmount
    end

-- FIXED_WINDOW Algorithm
elseif algorithm == "FIXED_WINDOW" then
    local maxRequests = bucketSize
    local windowSizeMs = rateOrWindow
    
    -- Calculate current window
    local currentWindow = math.floor(currentTimeMillis / windowSizeMs)
    local windowKey = bucketId .. ":window:" .. currentWindow
    
    -- Get current count for this window
    local currentCount = tonumber(redis.call("GET", windowKey)) or 0
    local availableCapacity = maxRequests - currentCount
    
    if availableCapacity >= requestedAmount then
        if useTokens then
            redis.call("INCRBY", windowKey, requestedAmount)
            redis.call("PEXPIRE", windowKey, windowSizeMs)
        end
        return 0
    else
        return requestedAmount - availableCapacity
    end

else
    -- Unknown algorithm, return error
    return -1
end