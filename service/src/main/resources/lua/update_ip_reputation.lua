-- Updates IP reputation score in Redis
-- Maintains score, last update timestamp, and violation count

local reputationKey = KEYS[1]

local scoreChange = tonumber(ARGV[1])
local currentTime = tonumber(ARGV[2])
local reason = ARGV[3]
local maxScore = tonumber(ARGV[4])
local minScore = tonumber(ARGV[5])
local decayRate = tonumber(ARGV[6])

local SCORE_FIELD = "score"
local TIME_FIELD = "time"
local COUNT_FIELD = "count"
local HISTORY_FIELD = "history"

-- Get current reputation data
local currentData = redis.call("HMGET", reputationKey, SCORE_FIELD, TIME_FIELD, COUNT_FIELD)
local currentScore = tonumber(currentData[1]) or 0.0
local lastUpdate = tonumber(currentData[2]) or currentTime
local violationCount = tonumber(currentData[3]) or 0

-- Apply time-based decay
local ageHours = (currentTime - lastUpdate) / (1000.0 * 3600.0)
local decayFactor = math.exp(-decayRate * ageHours)
local decayedScore = currentScore * decayFactor

-- Apply score change
local newScore = math.max(minScore, math.min(maxScore, decayedScore + scoreChange))

-- Update violation count if this is a negative score change
local newViolationCount = violationCount
if scoreChange < 0 then
    newViolationCount = violationCount + 1
end

-- Store updated reputation data
redis.call("HSET", reputationKey, 
    SCORE_FIELD, newScore,
    TIME_FIELD, currentTime,
    COUNT_FIELD, newViolationCount)

-- Add to history (keep last 10 entries)
local historyEntry = currentTime .. ":" .. reason .. ":" .. scoreChange
redis.call("LPUSH", reputationKey .. ":history", historyEntry)
redis.call("LTRIM", reputationKey .. ":history", 0, 9)

-- Set expiration (30 days)
redis.call("EXPIRE", reputationKey, 2592000)
redis.call("EXPIRE", reputationKey .. ":history", 2592000)

return {newScore, currentTime, newViolationCount}