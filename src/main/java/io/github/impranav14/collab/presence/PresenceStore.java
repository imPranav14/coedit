package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Presence in Redis (D-057): the only class that knows the key layout.
 *
 * <pre>
 * presence:doc:{docId}   HASH  replicaId -> StoredPresence JSON      PEXPIRE 2 x lease (safety net)
 * presence:leases        ZSET  "{docId}:{replicaId}" -> lease expiry, ms on Redis's clock
 * </pre>
 *
 * <p>Every write is a Lua script ({@code src/main/resources/redis/}), so each check-then-write is
 * atomic in Redis. Spring sends a script by its SHA1 ({@code EVALSHA}) and falls back to sending the
 * text ({@code EVAL}) the first time Redis doesn't know it.
 *
 * <p>Calls block the calling thread for one round trip (at most the 500 ms timeout), so they are
 * made from {@link PresenceWriter}'s thread, the maintenance thread and HTTP threads, never from the
 * STOMP threads that also carry edits (D-058). Failures surface as Spring's
 * {@link org.springframework.dao.DataAccessException}s; callers decide what that means.
 */
@Component
class PresenceStore {

	private static final Logger log = LoggerFactory.getLogger(PresenceStore.class);

	static final String STATE_PREFIX = "presence:doc:";
	static final String LEASES = "presence:leases";

	/** What {@link #put} did. */
	enum PutResult {
		/** A newer version was already stored; nothing written. */
		STALE,
		/** An existing entry was replaced and its lease extended. */
		REPLACED,
		/** The participant was not present before (first put, or back after being reaped). */
		NEW
	}

	/** One participant removed by the reaper; {@code lastState} is null if its state had already gone. */
	record Reaped(UUID documentId, String replicaId, StoredPresence lastState) {
	}

	private static final RedisScript<Long> PUT = script("presence-put.lua", Long.class);
	private static final RedisScript<Long> REMOVE = script("presence-remove.lua", Long.class);
	@SuppressWarnings("rawtypes")
	private static final RedisScript<List> REAP = script("presence-reap.lua", List.class);
	@SuppressWarnings("rawtypes")
	private static final RedisScript<List> SNAPSHOT = script("presence-snapshot.lua", List.class);

	private final StringRedisTemplate redis;
	private final JsonMapper json;

	PresenceStore(StringRedisTemplate redis, JsonMapper json) {
		this.redis = redis;
		this.json = json;
	}

	static String stateKey(UUID documentId) {
		return STATE_PREFIX + documentId;
	}

	static String leaseMember(UUID documentId, String replicaId) {
		return documentId + ":" + replicaId; // a UUID has no ':' and a replica ID can't contain one
	}

	/** Stores {@code state} unless a newer version is stored, and sets its lease to now + {@code lease}. */
	PutResult put(UUID documentId, StoredPresence state, Duration lease) {
		Long result = redis.execute(PUT, List.of(stateKey(documentId), LEASES),
			state.replicaId(), json.writeValueAsString(state), Long.toString(state.version()),
			Long.toString(lease.toMillis()), leaseMember(documentId, state.replicaId()));
		return switch (result.intValue()) {
			case 0 -> PutResult.STALE;
			case 1 -> PutResult.REPLACED;
			case 2 -> PutResult.NEW;
			default -> throw new IllegalStateException("presence-put.lua returned " + result);
		};
	}

	/** Removes the participant if its stored entry belongs to {@code sessionId}; true if removed. */
	boolean remove(UUID documentId, String replicaId, String sessionId) {
		Long result = redis.execute(REMOVE, List.of(stateKey(documentId), LEASES),
			replicaId, sessionId, leaseMember(documentId, replicaId));
		return result == 1L;
	}

	/** Removes up to {@code limit} participants whose lease has expired, in one atomic step. */
	List<Reaped> reap(int limit) {
		List<?> flat = redis.execute(REAP, List.of(LEASES), Integer.toString(limit), STATE_PREFIX);
		List<Reaped> reaped = new ArrayList<>(flat.size() / 2);
		for (int i = 0; i + 1 < flat.size(); i += 2) {
			String member = (String) flat.get(i);
			String state = (String) flat.get(i + 1);
			int sep = member.indexOf(':');
			UUID documentId;
			try {
				documentId = UUID.fromString(member.substring(0, sep));
			} catch (RuntimeException e) {
				log.warn("presence: reaped a lease with a malformed member {}; ignored", member);
				continue;
			}
			reaped.add(new Reaped(documentId, member.substring(sep + 1), state.isEmpty() ? null : parse(state)));
		}
		return reaped;
	}

	/** Everyone in the document with an unexpired lease. */
	List<StoredPresence> participants(UUID documentId) {
		List<?> states = redis.execute(SNAPSHOT, List.of(stateKey(documentId), LEASES), documentId + ":");
		List<StoredPresence> participants = new ArrayList<>(states.size());
		for (Object state : states) {
			StoredPresence parsed = parse((String) state);
			if (parsed != null) {
				participants.add(parsed);
			}
		}
		return participants;
	}

	/** Null (and a warning) for an entry this version of the app can't read; presence is best effort. */
	private StoredPresence parse(String state) {
		try {
			return json.readValue(state, StoredPresence.class);
		} catch (JacksonException e) {
			log.warn("presence: unreadable state in Redis, ignored: {}", e.getOriginalMessage());
			return null;
		}
	}

	private static <T> RedisScript<T> script(String file, Class<T> resultType) {
		return RedisScript.of(new ClassPathResource("redis/" + file), resultType);
	}
}
