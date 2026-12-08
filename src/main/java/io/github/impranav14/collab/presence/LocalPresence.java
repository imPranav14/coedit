package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.cluster.InstanceId;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The presence of the sessions connected to <b>this instance</b>: the truth that Redis mirrors
 * (D-058). Redis is the shared view for snapshots, expiry and (Phase 7) other instances; this map is
 * what this instance believes right now, and {@link PresenceWriter} brings Redis in line with it.
 *
 * <p>Besides current states it remembers <em>departed</em> entries: a session that disconnected,
 * whose Redis entry still has to be removed (by session, so a newer connection's entry survives).
 *
 * <p>Used from STOMP threads (updates), the disconnect listener, the writer thread and the
 * maintenance thread. Every method is {@code synchronized}: the operations are tiny map updates,
 * and one lock makes "replace the state and forget a pending removal" a single step.
 */
@Component
class LocalPresence {

	/** One participant of one document. */
	record Key(UUID documentId, String replicaId) {
	}

	/** One entry this instance held, as removed by {@link #removeSession} or {@link #removeAll}. */
	record Removed(Key key, StoredPresence state) {
	}

	/** Identifies this process in stored entries (shared with the cluster bus). New on every start. */
	private final String instanceId;
	private final Map<Key, StoredPresence> states = new HashMap<>();
	/** Key → session whose Redis entry must still be removed. */
	private final Map<Key, String> departed = new HashMap<>();

	LocalPresence(InstanceId instanceId) {
		this.instanceId = instanceId.value();
	}

	String instanceId() {
		return instanceId;
	}

	/**
	 * Records {@code state} as current unless a newer version is already held; false if stale.
	 * A new state cancels any pending removal for the key (the participant came back).
	 */
	synchronized boolean put(Key key, StoredPresence state) {
		StoredPresence current = states.get(key);
		if (current != null && current.version() > state.version()) {
			return false;
		}
		states.put(key, state);
		departed.remove(key);
		return true;
	}

	synchronized StoredPresence get(Key key) {
		return states.get(key);
	}

	/** Every key with a current state: what the renewer re-puts. */
	synchronized List<Key> keys() {
		return List.copyOf(states.keySet());
	}

	/**
	 * Removes every entry that belongs to {@code sessionId} (one per document the session was in)
	 * and remembers each as departed. Entries a newer session of the same replica took over are
	 * left alone.
	 */
	synchronized List<Removed> removeSession(String sessionId) {
		List<Removed> removed = new ArrayList<>();
		states.entrySet().removeIf(entry -> {
			if (!entry.getValue().sessionId().equals(sessionId)) {
				return false;
			}
			removed.add(new Removed(entry.getKey(), entry.getValue()));
			departed.put(entry.getKey(), sessionId);
			return true;
		});
		return removed;
	}

	/** The session whose Redis entry must be removed for {@code key}, if any; forgets it. */
	synchronized String takeDeparted(Key key) {
		return departed.remove(key);
	}

	/** Empties everything (shutdown) and returns what was current. */
	synchronized List<Removed> removeAll() {
		List<Removed> removed = new ArrayList<>();
		states.forEach((key, state) -> removed.add(new Removed(key, state)));
		states.clear();
		departed.clear();
		return removed;
	}
}
