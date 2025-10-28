-- Sliding window rate limiter implementation using Redis sorted sets
-- Tracks request timestamps within a sliding time window for more accurate rate limiting
-- compared to token bucket algorithms.
--
-- Arguments:
-- KEYS[1] - The sliding window key (sorted set)
-- ARGV[1] - Maximum requests allowed in the window (bucket size)
-- ARGV[2] - Window size in milliseconds
-- ARGV[3] - Current timestamp in milliseconds
-- ARGV[4] - Number of requests to add
-- ARGV[5] - Whether to apply changes ("true" or "false")
--
-- Returns:
-- Current number of requests in the sliding window after potential addition

local windowKey = KEYS[1]
local maxRequests = tonumber(ARGV[1])
local windowSizeMillis = tonumber(ARGV[2])
local currentTimeMillis = tonumber(ARGV[3])
local requestsToAdd = tonumber(ARGV[4])
local applyChanges = ARGV[5] and string.lower(ARGV[5]) == "true"

-- Calculate the start of the current sliding window
local windowStart = currentTimeMillis - windowSizeMillis

-- Remove expired entries (older than window start)
redis.call("ZREMRANGEBYSCORE", windowKey, "-inf", windowStart)

-- Count current requests in the window
local currentRequests = redis.call("ZCARD", windowKey)

-- If applying changes and we have capacity, add the new requests
if applyChanges and (currentRequests + requestsToAdd <= maxRequests) then
    -- Add new request entries with current timestamp as both score and value
    -- Use unique values by appending a counter to avoid duplicate scores
    for i = 1, requestsToAdd do
        local uniqueValue = currentTimeMillis .. ":" .. i
        redis.call("ZADD", windowKey, currentTimeMillis, uniqueValue)
    end
    
    -- Set expiration for the key to clean up automatically
    -- Add some buffer to the window size to account for clock skew
    local ttlSeconds = math.ceil((windowSizeMillis + 60000) / 1000)
    redis.call("EXPIRE", windowKey, ttlSeconds)
    
    currentRequests = currentRequests + requestsToAdd
elseif not applyChanges then
    -- For check-only operations, return what the count would be
    currentRequests = currentRequests + requestsToAdd
end

return currentRequests