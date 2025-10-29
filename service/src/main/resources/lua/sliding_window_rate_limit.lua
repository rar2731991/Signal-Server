-- Sliding window rate limiter using Redis sorted sets
-- This script maintains a sliding window of requests and enforces rate limits
-- based on the number of requests in the current window.

local key = KEYS[1]
local windowSizeMs = tonumber(ARGV[1])
local maxRequests = tonumber(ARGV[2])
local currentTimeMs = tonumber(ARGV[3])
local requestCount = tonumber(ARGV[4])
local applyChanges = ARGV[5] and string.lower(ARGV[5]) == "true"

-- Calculate window start time
local windowStart = currentTimeMs - windowSizeMs

-- Remove expired entries (older than window start)
redis.call("ZREMRANGEBYSCORE", key, "-inf", windowStart)

-- Count current requests in the window
local currentCount = redis.call("ZCARD", key)

-- Check if adding the new requests would exceed the limit
local totalAfterRequest = currentCount + requestCount
if totalAfterRequest > maxRequests then
    -- Return the deficit (how many requests over the limit)
    return totalAfterRequest - maxRequests
end

-- If we're within limits and should apply changes, add the requests
if applyChanges then
    -- Add new requests to the sorted set with current timestamp as score
    for i = 1, requestCount do
        -- Use unique member names to avoid collisions
        local member = currentTimeMs .. ":" .. i
        redis.call("ZADD", key, currentTimeMs, member)
    end
    
    -- Set expiration to window size + some buffer to clean up old keys
    local ttlMs = windowSizeMs + 60000  -- Add 1 minute buffer
    redis.call("PEXPIRE", key, ttlMs)
end

-- Return 0 to indicate success (no deficit)
return 0