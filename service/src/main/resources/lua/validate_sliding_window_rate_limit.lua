-- Sliding Window Rate Limiter Implementation
-- This script implements a sliding window rate limiter using Redis sorted sets.
-- It maintains precise rate limiting over a sliding time window by tracking individual request timestamps.
-- 
-- Arguments:
-- KEYS[1] - The rate limiter key (bucket identifier)
-- ARGV[1] - Maximum requests allowed in the window
-- ARGV[2] - Window size in milliseconds
-- ARGV[3] - Current timestamp in milliseconds
-- ARGV[4] - Number of requests to consume
-- ARGV[5] - Whether to actually consume the requests ("true" or "false")
-- ARGV[6] - Window precision (number of sub-windows for memory optimization)
--
-- Returns:
-- 0 if the request is allowed (enough capacity available)
-- Positive number indicating how many requests over the limit

local bucketId = KEYS[1]
local maxRequests = tonumber(ARGV[1])
local windowSizeMs = tonumber(ARGV[2])
local currentTimeMs = tonumber(ARGV[3])
local requestedAmount = tonumber(ARGV[4])
local useTokens = ARGV[5] and string.lower(ARGV[5]) == "true"
local windowPrecision = tonumber(ARGV[6]) or 10

-- Calculate window boundaries
local windowStart = currentTimeMs - windowSizeMs
local subWindowSize = windowSizeMs / windowPrecision

-- Clean up old entries outside the sliding window
redis.call("ZREMRANGEBYSCORE", bucketId, "-inf", windowStart)

-- Count current requests in the window
local currentCount = redis.call("ZCARD", bucketId)

-- Check if we have enough capacity
local availableCapacity = maxRequests - currentCount
if availableCapacity >= requestedAmount then
    if useTokens then
        -- Add the new requests to the window
        -- Use sub-window timestamps to reduce memory usage while maintaining accuracy
        local subWindowIndex = math.floor((currentTimeMs - windowStart) / subWindowSize)
        local subWindowTimestamp = windowStart + (subWindowIndex * subWindowSize)
        
        -- Add multiple entries if requestedAmount > 1
        for i = 1, requestedAmount do
            -- Use slightly different scores to avoid collisions while maintaining order
            local score = subWindowTimestamp + (i - 1) * 0.001
            redis.call("ZADD", bucketId, score, currentTimeMs .. ":" .. i)
        end
        
        -- Set expiration to window size + buffer to ensure cleanup
        redis.call("PEXPIRE", bucketId, windowSizeMs + 1000)
    end
    return 0
else
    -- Return the deficit (how many requests over the limit)
    return requestedAmount - availableCapacity
end