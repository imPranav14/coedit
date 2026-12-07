package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.LocalPresence.Key;
import io.github.impranav14.collab.presence.LocalPresence.Removed;
import io.github.impranav14.collab.presence.PresenceStore.Reaped;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

/**
 * Keeps presence true over time (D-056, D-057):
 * <ul>
 * <li><b>Renew</b> (every 10 s): re-put every participant this instance holds, extending its lease.
 * If the instance dies, renewals stop and its participants expire.</li>
 * <li><b>Reap</b> (every 5 s): remove expired leases and announce "left". If a reaped participant is
 * still connected here (its lease lapsed during a Redis outage or a long pause), it is put back
 * instead.</li>
 * <li><b>Disconnect</b>: a closed session (clean close, network error, or missed STOMP heartbeats)
 * leaves at once: "left" is announced and its Redis entry removed.</li>
 * </ul>
 *
 * <p>The two timers run on one thread of their own rather than {@code @Scheduled}: the STOMP broker
 * already defines a {@code TaskScheduler} bean, and which scheduler {@code @Scheduled} would pick up
 * is then a question of bean resolution, not of this class. A task passed to
 * {@code scheduleWithFixedDelay} is silently cancelled if it ever throws, so both catch everything.
 */
@Component
class PresenceMaintenance {

	/** Most leases removed per reap call; a reap pass makes at most {@link #MAX_REAP_CALLS} calls. */
	static final int REAP_BATCH = 100;
	private static final int MAX_REAP_CALLS = 10;

	private final LocalPresence local;
	private final PresenceWriter writer;
	private final PresenceStore store;
	private final PresenceEvents events;
	private final PresenceProperties properties;
	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
		Thread.ofPlatform().name("presence-maintenance").daemon(true).factory());

	PresenceMaintenance(LocalPresence local, PresenceWriter writer, PresenceStore store, PresenceEvents events,
		PresenceProperties properties) {
		this.local = local;
		this.writer = writer;
		this.store = store;
		this.events = events;
		this.properties = properties;
	}

	@PostConstruct
	void start() {
		long renew = properties.renewInterval().toMillis();
		long reap = properties.reapInterval().toMillis();
		// fixed delay: the next run starts a full interval after the previous one ends, so runs never pile up
		timer.scheduleWithFixedDelay(this::renewAll, renew, renew, TimeUnit.MILLISECONDS);
		timer.scheduleWithFixedDelay(this::reapExpired, reap, reap, TimeUnit.MILLISECONDS);
	}

	@PreDestroy
	void stop() {
		timer.shutdownNow();
	}

	void renewAll() {
		try {
			for (Key key : local.keys()) {
				writer.markDirty(key);
			}
		} catch (RuntimeException e) {
			writer.logFailure("renewing presence", e);
		}
	}

	void reapExpired() {
		try {
			for (int call = 0; call < MAX_REAP_CALLS; call++) {
				List<Reaped> reaped = store.reap(REAP_BATCH);
				for (Reaped r : reaped) {
					Key key = new Key(r.documentId(), r.replicaId());
					if (local.get(key) != null) {
						writer.markDirty(key); // still connected here: put it back
					} else {
						// Its lease lapsed, so whoever held it is gone. No version: if it comes back
						// with the same state, clients must accept it again.
						events.left(r.documentId(), r.replicaId(), null);
					}
				}
				if (reaped.size() < REAP_BATCH) {
					return;
				}
			}
		} catch (RuntimeException e) {
			writer.logFailure("reaping expired presence", e);
		}
	}

	/**
	 * Spring publishes this when a STOMP session ends for any reason, including the broker closing it
	 * after missed heartbeats. Only entries still owned by this session are removed: after a
	 * reconnect, the newer session owns them (D-049).
	 */
	@EventListener
	void onDisconnect(SessionDisconnectEvent event) {
		for (Removed removed : local.removeSession(event.getSessionId())) {
			events.left(removed.key().documentId(), removed.key().replicaId(), removed.state().version());
			writer.markDirty(removed.key());
		}
	}
}
