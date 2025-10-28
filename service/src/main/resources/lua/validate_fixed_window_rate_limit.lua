-- Fixed window rate limiter script
-- Uses a simple counter that resets at fixed intervals
-- Arguments: bucketSize, currentWindow, requestedAmount, useTokens, windowSizeMs

local bucketId = KEYS[1]

local bucketSize = tonumber(ARGV[1])
local currentWindow = tonumber(ARGV[2])
local requestedAmount = tonumber(ARGV[3])
local useTokens = ARGV[4] and string.lower(ARGV[4]) == "true"
local windowSizeMs = tonumber(ARGV[5])

-- Get current count for this window
local currentCount = tonumber(redis.call("GET", bucketId) or "0")

-- Check if we have enough capacity
local availableCapacity = bucketSize - currentCount
if availableCapacity >= requestedAmount then
    if useTokens then
        -- Increment the counter
        local newCount = redis.call("INCRBY", bucketId, requestedAmount)
        
        -- Set expiration for the key (window size + buffer)
        redis.call("PEXPIRE", bucketId, windowSizeMs + 1000)
    end
    return 0
else
    return requestedAmount - availableCapacity
end