-- Remove every participant whose lease has expired, at most ARGV[1] per call (D-057).
-- Atomic: a renewal cannot slip in between "this lease has expired" and "delete it", so a
-- participant whose lease was just extended is never removed.
--
-- KEYS[1] = presence:leases
-- ARGV[1] = most members to remove in this call
-- ARGV[2] = state hash key prefix, "presence:doc:"
--
-- Returns a flat list: member, state JSON (or "" if the state had already gone), member, ...
--
-- Note: the state hashes are named here, not in KEYS. Standalone Redis allows that; Redis Cluster
-- would not (keys must be declared and live in one slot). Production on a cluster would keep one
-- lease ZSET per document with a hash tag, e.g. presence:{docId}:leases.

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local expired = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now, 'LIMIT', 0, tonumber(ARGV[1]))

local result = {}
for _, member in ipairs(expired) do
  local sep = string.find(member, ':', 1, true)
  local hash = ARGV[2] .. string.sub(member, 1, sep - 1)
  local replica = string.sub(member, sep + 1)
  local state = redis.call('HGET', hash, replica)
  redis.call('ZREM', KEYS[1], member)
  redis.call('HDEL', hash, replica)
  table.insert(result, member)
  table.insert(result, state or '')
end
return result
