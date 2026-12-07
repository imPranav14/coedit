-- Store one participant's presence and extend its lease (D-057). Also used for renewals.
-- Redis runs a script to completion with no other command in between, so the version check and
-- the writes below are one atomic step.
--
-- KEYS[1] = presence:doc:{docId}   HASH  replicaId -> state JSON
-- KEYS[2] = presence:leases        ZSET  "{docId}:{replicaId}" -> lease expiry (ms, Redis clock)
-- ARGV[1] = replicaId
-- ARGV[2] = state JSON (has "version" and "sessionId")
-- ARGV[3] = version of that state
-- ARGV[4] = lease length in ms
-- ARGV[5] = lease member "{docId}:{replicaId}"
--
-- Returns 0 if a newer version is already stored (nothing written), 1 if an existing entry was
-- replaced, 2 if the participant was not present before.

local old = redis.call('HGET', KEYS[1], ARGV[1])
if old then
  local oldVersion = cjson.decode(old).version
  if oldVersion and oldVersion > tonumber(ARGV[3]) then
    return 0
  end
end

-- Redis's own clock decides every lease, so server instances' clocks never need to agree.
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local lease = tonumber(ARGV[4])

redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
redis.call('ZADD', KEYS[2], now + lease, ARGV[5])
-- Safety net: if every instance dies, the document's hash disappears by itself.
redis.call('PEXPIRE', KEYS[1], 2 * lease)

if old then
  return 1
end
return 2
