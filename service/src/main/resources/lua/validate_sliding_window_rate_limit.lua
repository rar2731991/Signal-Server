-- Sliding window rate limiter implementation using Redis sorted sets
-- This script maintains a sliding window of requests and enforces rate limits
-- based on the number of requests within the time window.

local windowKey = KEYS[1]

local maxRequests = tonumber(ARGV[1])
local windowDurationMs = tonumber(ARGV[2])
local currentTimeMs = tonumber(ARGV[3])
local requestAmount = tonumber(ARGV[4])
local applyChanges = ARGV[5] and string.lower(ARGV[5]) == "true"

-- Calculate the start of the current window
local windowStart = currentTimeMs - windowDurationMs

-- Remove expired entries (older than the window start)
redis.call("ZREMRANGEBYSCORE", windowKey, "-inf", windowStart)

-- Count current requests in the window
local currentCount = redis.call("ZCARD", windowKey)

-- If applying changes and we have capacity, add the new requests
if applyChanges and (currentCount + requestAmount <= maxRequests) then
    -- Add new request entries with current timestamp as score
    for i = 1, requestAmount do
        -- Use timestamp + microsecond counter to ensure uniqueness
        local uniqueScore = currentTimeMs + (i / 1000000.0)
        redis.call("ZADD", windowKey, uniqueScore, currentTimeMs .. ":" .. i)
    end
    
    -- Set expiration for the key (window duration + some buffer)
    local ttlMs = windowDurationMs + 60000  -- Add 1 minute buffer
    redis.call("PEXPIRE", windowKey, ttlMs)
    
    -- Return the new count
    return currentCount + requestAmount
else
    -- Return current count without changes
    return currentCount
end