package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.LocalPresence.Key;
import io.github.impranav14.collab.presence.LocalPresence.Removed;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import jakarta.annotation.PreDestroy;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Brings Redis in line with {@link LocalPresence}, on one background thread (D-058).
 *
 * <p>Callers only say <em>which participant changed</em> ({@link #markDirty}); they never wait for
 * Redis. The writer thread later writes whatever is current for that key at that moment: the
 * state if there is one, otherwise the pending removal. So
 * <ul>
 * <li>50 cursor moves before the thread gets to the key become one Redis write (the latest);</li>
 * <li>no ordering race can write an old value over a new one or resurrect a departed participant,
 * because nothing old is ever queued, only keys;</li>
 * <li>a slow or unreachable Redis delays presence only. Edits never pass through here.</li>
 * </ul>
 *
 * <p>The queue holds each key at most once, so it is bounded by the number of participants.
 * A failed write is logged (at most every 10 s) and dropped: the next renewal (≤ 10 s) marks the key
 * dirty again, so Redis heals by itself once it is back. A failed removal is left to the lease,
 * which expires within 30 s and is then reaped.
 */
@Component
class PresenceWriter {

	private static final Logger log = LoggerFactory.getLogger(PresenceWriter.class);
	private static final long LOG_EVERY_MILLIS = 10_000;

	private final PresenceStore store;
	private final LocalPresence local;
	private final PresenceEvents events;
	private final PresenceProperties properties;

	private final Set<Key> dirty = ConcurrentHashMap.newKeySet();
	/**
	 * Participants this writer has stored in Redis and not removed since. Only the writer thread
	 * touches it. If Redis later says one of them is NEW, Redis lost it (reaped, or Redis restarted)
	 * and others may have been told it left, so it is announced again; a first write is not, because
	 * the controller already broadcast it.
	 */
	private final Set<Key> stored = new HashSet<>();
	private final ExecutorService thread = Executors.newSingleThreadExecutor(
		Thread.ofPlatform().name("presence-writer").daemon(true).factory());
	private final AtomicLong lastFailureLog = new AtomicLong();

	PresenceWriter(PresenceStore store, LocalPresence local, PresenceEvents events, PresenceProperties properties) {
		this.store = store;
		this.local = local;
		this.events = events;
		this.properties = properties;
	}

	/** Schedules a write of {@code key}'s current local state (or its removal). Never blocks. */
	void markDirty(Key key) {
		if (!dirty.add(key)) {
			return; // already queued; the write will pick up the latest state
		}
		try {
			thread.execute(() -> flush(key));
		} catch (RejectedExecutionException e) {
			dirty.remove(key); // shutting down
		}
	}

	private void flush(Key key) {
		// Clear the flag first: a change made from here on queues the key again, so it isn't missed.
		dirty.remove(key);
		try {
			StoredPresence state = local.get(key);
			if (state != null) {
				PresenceStore.PutResult result = store.put(key.documentId(), state, properties.lease());
				if (result == PresenceStore.PutResult.NEW && stored.contains(key)) {
					events.update(key.documentId(), state); // back after Redis lost it: show it again
				}
				if (result != PresenceStore.PutResult.STALE) {
					stored.add(key);
				}
				return;
			}
			String sessionId = local.takeDeparted(key);
			if (sessionId != null) {
				store.remove(key.documentId(), key.replicaId(), sessionId);
				stored.remove(key);
			}
		} catch (RuntimeException e) {
			logFailure("writing presence for " + key, e);
		}
	}

	/** Logs at WARN at most once per 10 s, so an outage doesn't flood the log. */
	void logFailure(String what, RuntimeException e) {
		long now = System.currentTimeMillis();
		long last = lastFailureLog.get();
		if (now - last >= LOG_EVERY_MILLIS && lastFailureLog.compareAndSet(last, now)) {
			log.warn("presence: {} failed (Redis unavailable?); editing is unaffected, presence will catch up: {}",
				what, e.toString());
		} else {
			log.debug("presence: {} failed", what, e);
		}
	}

	/**
	 * Clean shutdown: stop the thread, then remove this instance's participants from Redis directly,
	 * so others don't see them for a whole lease. Best effort: if Redis is down, the leases expire.
	 */
	@PreDestroy
	void shutdown() throws InterruptedException {
		thread.shutdownNow();
		thread.awaitTermination(1, TimeUnit.SECONDS);
		for (Removed removed : local.removeAll()) {
			try {
				store.remove(removed.key().documentId(), removed.key().replicaId(), removed.state().sessionId());
			} catch (RuntimeException e) {
				logFailure("removing presence at shutdown", e);
				return; // Redis is unreachable; don't wait 500 ms per participant
			}
		}
	}
}
