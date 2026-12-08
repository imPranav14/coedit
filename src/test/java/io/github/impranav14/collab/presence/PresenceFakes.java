package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.LocalPresence.Key;
import io.github.impranav14.collab.presence.PresenceMessages.Anchor;
import io.github.impranav14.collab.presence.PresenceMessages.Bias;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Hand-written fakes for the presence classes' collaborators, so the writer and the maintenance
 * jobs can be tested without Redis or a broker, and with the writer thread stopped at a known point.
 */
final class PresenceFakes {

	private PresenceFakes() {
	}

	static final PresenceProperties PROPERTIES =
		new PresenceProperties(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(5));

	static StoredPresence state(String replica, String session, long version) {
		return new StoredPresence(replica, session, "instance", version, "n" + version, new Anchor(null, Bias.AFTER), null);
	}

	/** Records every call; can hold the first put until released; can be told to fail. */
	static final class Store extends PresenceStore {

		final List<String> calls = Collections.synchronizedList(new ArrayList<>());
		final Deque<List<Reaped>> reapResults = new ArrayDeque<>();
		volatile PutResult putResult = PutResult.REPLACED;
		volatile RuntimeException failWith;
		volatile CountDownLatch holdFirstPut;
		final CountDownLatch firstPutEntered = new CountDownLatch(1);
		int reapCalls;

		Store() {
			super(null, null);
		}

		@Override
		PutResult put(UUID documentId, StoredPresence state, Duration lease) {
			calls.add("put " + state.replicaId() + " v" + state.version() + " " + state.sessionId());
			firstPutEntered.countDown();
			CountDownLatch hold = holdFirstPut;
			if (hold != null) {
				holdFirstPut = null;
				await(hold);
			}
			if (failWith != null) {
				throw failWith;
			}
			return putResult;
		}

		@Override
		boolean remove(UUID documentId, String replicaId, String sessionId) {
			calls.add("remove " + replicaId + " " + sessionId);
			if (failWith != null) {
				throw failWith;
			}
			return true;
		}

		@Override
		synchronized List<Reaped> reap(int limit) {
			reapCalls++;
			if (failWith != null) {
				throw failWith;
			}
			List<Reaped> next = reapResults.poll();
			return next == null ? List.of() : next;
		}
	}

	/** Records the events instead of publishing them. */
	static final class Events extends PresenceEvents {

		final List<String> published = Collections.synchronizedList(new ArrayList<>());

		Events() {
			super(null, null);
		}

		@Override
		void update(UUID documentId, StoredPresence state) {
			published.add("update " + state.replicaId() + " v" + state.version());
		}

		@Override
		void left(UUID documentId, String replicaId, Long version) {
			published.add("left " + replicaId + " " + version);
		}
	}

	/** Records which keys were marked dirty instead of writing them. */
	static final class Writer extends PresenceWriter {

		final List<Key> marked = Collections.synchronizedList(new ArrayList<>());

		Writer(LocalPresence local) {
			super(new Store(), local, new Events(), PROPERTIES);
		}

		@Override
		void markDirty(Key key) {
			marked.add(key);
		}
	}

	static void await(CountDownLatch latch) {
		try {
			if (!latch.await(10, TimeUnit.SECONDS)) {
				throw new AssertionError("timed out waiting for a latch");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	/** Waits until {@code condition} holds (10 s at most); for effects of the writer's own thread. */
	static void eventually(Supplier<Boolean> condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!condition.get()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting until " + what);
			}
			Thread.sleep(5);
		}
	}
}
