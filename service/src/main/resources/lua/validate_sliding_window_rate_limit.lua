-- Sliding window rate limiter script
-- Maintains a rolling window of requests using a sorted set
-- Arguments: bucketSize, windowSizeMs, currentTimeMs, requestedAmount, useTokens

local bucketId = KEYS[1]

local bucketSize = tonumber(ARGV[1])
local windowSizeMs = tonumber(ARGV[2])
local currentTimeMs = tonumber(ARGV[3])
local requestedAmount = tonumber(ARGV[4])
local useTokens = ARGV[5] and string.lower(ARGV[5]) == "true"

-- Calculate window boundaries
local windowStart = currentTimeMs - windowSizeMs

-- Remove expired entries from the sorted set
redis.call("ZREMRANGEBYSCORE", bucketId, "-inf", windowStart)

-- Count current requests in the window
local currentCount = redis.call("ZCARD", bucketId)

-- Check if we have enough capacity
local availableCapacity = bucketSize - currentCount
if availableCapacity >= requestedAmount then
    if useTokens then
        -- Add the new requests to the window
        for i = 1, requestedAmount do
            local score = currentTimeMs + (i - 1) * 0.001 -- Add small offset to avoid collisions
            local member = currentTimeMs .. ":" .. i
            redis.call("ZADD", bucketId, score, member)
        end
        
        -- Set expiration for the key
        redis.call("PEXPIRE", bucketId, windowSizeMs + 1000) -- Add buffer for cleanup
    end
    return 0
else
    return requestedAmount - availableCapacity
end