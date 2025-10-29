-- Fixed window rate limiter using Redis counters
-- This script implements a simple fixed window rate limiter that resets
-- the counter at fixed intervals.

local key = KEYS[1]
local windowSizeMs = tonumber(ARGV[1])
local maxRequests = tonumber(ARGV[2])
local currentTimeMs = tonumber(ARGV[3])
local requestCount = tonumber(ARGV[4])
local applyChanges = ARGV[5] and string.lower(ARGV[5]) == "true"

-- Calculate the current window start time
local windowStart = math.floor(currentTimeMs / windowSizeMs) * windowSizeMs
local windowKey = key .. ":" .. windowStart

-- Get current count for this window
local currentCount = tonumber(redis.call("GET", windowKey)) or 0

-- Check if adding the new requests would exceed the limit
local totalAfterRequest = currentCount + requestCount
if totalAfterRequest > maxRequests then
    -- Return the deficit (how many requests over the limit)
    return totalAfterRequest - maxRequests
end

-- If we're within limits and should apply changes, increment the counter
if applyChanges then
    redis.call("INCRBY", windowKey, requestCount)
    
    -- Set expiration to window size + some buffer to clean up old keys
    local ttlMs = windowSizeMs + 60000  -- Add 1 minute buffer
    redis.call("PEXPIRE", windowKey, ttlMs)
end

-- Return 0 to indicate success (no deficit)
return 0