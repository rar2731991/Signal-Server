-- Retrieves behavior data for analysis
-- Returns action counts, unique IPs, and other metrics within the analysis window

local behaviorKey = KEYS[1]

local currentTime = tonumber(ARGV[1])
local analysisWindowMs = tonumber(ARGV[2])

local ACTIONS_FIELD = "actions"
local IPS_FIELD = "ips"
local AGENTS_FIELD = "agents"

local windowStart = currentTime - analysisWindowMs

-- Get recent actions within the analysis window
local allActions = redis.call("LRANGE", behaviorKey .. ":" .. ACTIONS_FIELD, 0, -1)
local recentActions = {}
local actionCount = 0

for i, actionEntry in ipairs(allActions) do
    local timestamp = tonumber(string.match(actionEntry, "^(%d+):"))
    if timestamp and timestamp >= windowStart then
        table.insert(recentActions, actionEntry)
        actionCount = actionCount + 1
    end
end

-- Get unique IP count
local uniqueIpCount = redis.call("SCARD", behaviorKey .. ":" .. IPS_FIELD)

-- Get unique user agent count
local uniqueAgentCount = redis.call("SCARD", behaviorKey .. ":" .. AGENTS_FIELD)

-- Analyze time patterns (simplified)
local hasUnusualTimePatterns = false
local hourCounts = {}
for i, actionEntry in ipairs(recentActions) do
    local timestamp = tonumber(string.match(actionEntry, "^(%d+):"))
    if timestamp then
        local hour = math.floor((timestamp / 1000 / 3600) % 24)
        hourCounts[hour] = (hourCounts[hour] or 0) + 1
        -- Check for unusual night activity
        if (hour < 2 or hour > 23) and hourCounts[hour] > 3 then
            hasUnusualTimePatterns = true
        end
    end
end

return {
    tostring(actionCount),
    tostring(uniqueIpCount),
    tostring(uniqueAgentCount),
    tostring(hasUnusualTimePatterns and 1 or 0)
}