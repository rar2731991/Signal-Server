-- Updates behavior tracking data in Redis
-- Maintains action history, IP addresses, and user agents for analysis

local behaviorKey = KEYS[1]

local actionType = ARGV[1]
local timestamp = tonumber(ARGV[2])
local ipAddress = ARGV[3]
local userAgent = ARGV[4]
local maxHistorySize = tonumber(ARGV[5])
local retentionPeriodMs = tonumber(ARGV[6])

local ACTIONS_FIELD = "actions"
local IPS_FIELD = "ips"
local AGENTS_FIELD = "agents"
local LAST_UPDATE_FIELD = "last_update"

-- Add action to history
local actionEntry = timestamp .. ":" .. actionType
redis.call("LPUSH", behaviorKey .. ":" .. ACTIONS_FIELD, actionEntry)
redis.call("LTRIM", behaviorKey .. ":" .. ACTIONS_FIELD, 0, maxHistorySize - 1)

-- Track unique IP addresses
redis.call("SADD", behaviorKey .. ":" .. IPS_FIELD, ipAddress)

-- Track unique user agents
redis.call("SADD", behaviorKey .. ":" .. AGENTS_FIELD, userAgent)

-- Update last activity timestamp
redis.call("HSET", behaviorKey, LAST_UPDATE_FIELD, timestamp)

-- Set expiration for all keys
local ttlSeconds = math.ceil(retentionPeriodMs / 1000)
redis.call("EXPIRE", behaviorKey, ttlSeconds)
redis.call("EXPIRE", behaviorKey .. ":" .. ACTIONS_FIELD, ttlSeconds)
redis.call("EXPIRE", behaviorKey .. ":" .. IPS_FIELD, ttlSeconds)
redis.call("EXPIRE", behaviorKey .. ":" .. AGENTS_FIELD, ttlSeconds)

return "OK"