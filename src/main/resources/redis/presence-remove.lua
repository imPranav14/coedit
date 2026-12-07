-- Remove one participant on a clean disconnect (D-057), but only if the stored entry still belongs
-- to the disconnecting session. After a reconnect the newer session owns the entry, and the old
-- session's late disconnect must not delete it (newest session wins, D-049).
--
-- KEYS[1] = presence:doc:{docId}, KEYS[2] = presence:leases
-- ARGV[1] = replicaId, ARGV[2] = sessionId, ARGV[3] = lease member "{docId}:{replicaId}"
--
-- Returns 1 if removed, 0 if not (absent, or owned by another session).

local old = redis.call('HGET', KEYS[1], ARGV[1])
if not old then
  -- No state: any lease left behind is an orphan (put writes both together), so drop it.
  redis.call('ZREM', KEYS[2], ARGV[3])
  return 0
end
if cjson.decode(old).sessionId ~= ARGV[2] then
  return 0
end
redis.call('HDEL', KEYS[1], ARGV[1])
redis.call('ZREM', KEYS[2], ARGV[3])
return 1
