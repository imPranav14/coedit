-- Everyone in one document whose lease has not expired. Entries that expired but were not reaped
-- yet (the reaper runs every few seconds) are left out, so a joiner never sees them.
--
-- KEYS[1] = presence:doc:{docId}, KEYS[2] = presence:leases
-- ARGV[1] = lease member prefix "{docId}:"
--
-- Returns the state JSON of each live participant.

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local entries = redis.call('HGETALL', KEYS[1])

local result = {}
for i = 1, #entries, 2 do
  local expiry = redis.call('ZSCORE', KEYS[2], ARGV[1] .. entries[i])
  if expiry and tonumber(expiry) > now then
    table.insert(result, entries[i + 1])
  end
end
return result
