-- Sliding window rate limiter implementation
-- This script implements a sliding window rate limiter using Redis sorted sets
-- to track requests within a time window.
--
-- KEYS[1] = rate limiter key
-- ARGV[1] = window size in milliseconds
-- ARGV[2] = max requests per window
-- ARGV[3] = current timestamp in milliseconds
-- ARGV[4] = requested permits (default 1)
-- ARGV[5] = apply changes (true/false)
--
-- Returns:
-- 0 if request is allowed
-- deficit amount if request is denied

local key = KEYS[1]
local windowSizeMs = tonumber(ARGV[1])
local maxRequests = tonumber(ARGV[2])
local currentTimeMs = tonumber(ARGV[3])
local requestedPermits = tonumber(ARGV[4]) or 1
local applyChanges = ARGV[5] and string.lower(ARGV[5]) == "true"

-- Calculate window start time
local windowStartMs = currentTimeMs - windowSizeMs

-- Remove expired entries (older than window start)
redis.call("ZREMRANGEBYSCORE", key, "-inf", windowStartMs)

-- Count current requests in the window
local currentCount = redis.call("ZCARD", key)

-- Check if we can accommodate the requested permits
if currentCount + requestedPermits <= maxRequests then
    if applyChanges then
        -- Add the new request(s) to the window
        for i = 1, requestedPermits do
            -- Use microsecond precision to handle multiple requests at same millisecond
            local timestamp = currentTimeMs * 1000 + i
            redis.call("ZADD", key, timestamp, timestamp)
        end
        
        -- Set expiration for the key (window size + some buffer)
        local ttlMs = windowSizeMs + 60000  -- Add 1 minute buffer
        redis.call("PEXPIRE", key, ttlMs)
    end
    return 0
else
    -- Calculate deficit
    local deficit = (currentCount + requestedPermits) - maxRequests
    return deficit
end