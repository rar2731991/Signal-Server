-- Retrieves IP reputation score from Redis with time-based decay

local reputationKey = KEYS[1]

local currentTime = tonumber(ARGV[1])
local decayRate = tonumber(ARGV[2])

local SCORE_FIELD = "score"
local TIME_FIELD = "time"
local COUNT_FIELD = "count"

-- Get current reputation data
local currentData = redis.call("HMGET", reputationKey, SCORE_FIELD, TIME_FIELD, COUNT_FIELD)
local currentScore = tonumber(currentData[1]) or 0.0
local lastUpdate = tonumber(currentData[2]) or currentTime
local violationCount = tonumber(currentData[3]) or 0

-- Apply time-based decay
local ageHours = (currentTime - lastUpdate) / (1000.0 * 3600.0)
local decayFactor = math.exp(-decayRate * ageHours)
local decayedScore = currentScore * decayFactor

-- Update the score with decay if significant time has passed
if ageHours > 1.0 then
    redis.call("HSET", reputationKey, 
        SCORE_FIELD, decayedScore,
        TIME_FIELD, currentTime)
end

return {tostring(decayedScore), tostring(lastUpdate), tostring(violationCount)}