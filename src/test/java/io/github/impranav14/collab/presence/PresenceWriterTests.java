package io.github.impranav14.collab.presence;

import static io.github.impranav14.collab.presence.PresenceFakes.eventually;
import static io.github.impranav14.collab.presence.PresenceFakes.state;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.cluster.InstanceId;
import io.github.impranav14.collab.presence.LocalPresence.Key;
import io.github.impranav14.collab.presence.PresenceStore.PutResult;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

/**
 * {@link PresenceWriter} with a fake store whose first put can be held, so the writer thread is
 * stopped at a known point while the test changes local state (D-058: keys, not values).
 */
class PresenceWriterTests {

	private final UUID doc = UUID.randomUUID();
	private final Key alice = new Key(doc, "alice");
	private final Key barrier = new Key(doc, "barrier");

	private LocalPresence local;
	private PresenceFakes.Store store;
	private PresenceFakes.Events events;
	private PresenceWriter writer;

	@BeforeEach
	void setUp() {
		local = new LocalPresence(new InstanceId());
		store = new PresenceFakes.Store();
		events = new PresenceFakes.Events();
		writer = new PresenceWriter(store, local, events, PresenceFakes.PROPERTIES);
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		writer.shutdown();
	}

	/** Everything marked before this has been written: the writer has one thread and a FIFO queue. */
	private void drain() throws InterruptedException {
		local.put(barrier, state("barrier", "s", 1));
		writer.markDirty(barrier);
		eventually(() -> store.calls.contains("put barrier v1 s"), "the barrier is written");
		// The barrier is a participant too: forget its own effects so assertions see only the test's.
		store.calls.remove("put barrier v1 s");
		events.published.remove("update barrier v1");
	}

	@Test
	void manyChangesWhileTheWriterIsBusyBecomeOneWriteOfTheLatest() throws InterruptedException {
		CountDownLatch release = new CountDownLatch(1);
		store.holdFirstPut = release;
		local.put(alice, state("alice", "s1", 1));
		writer.markDirty(alice);
		PresenceFakes.await(store.firstPutEntered);       // the writer thread is inside put(v1)

		for (long v = 2; v <= 50; v++) {
			local.put(alice, state("alice", "s1", v));
			writer.markDirty(alice);
		}
		release.countDown();
		drain();

		assertThat(store.calls).containsExactly("put alice v1 s1", "put alice v50 s1");
	}

	@Test
	void aDepartureQueuedBehindAWriteIsNotUndoneByIt() throws InterruptedException {
		CountDownLatch release = new CountDownLatch(1);
		store.holdFirstPut = release;
		local.put(alice, state("alice", "s1", 1));
		writer.markDirty(alice);
		PresenceFakes.await(store.firstPutEntered);

		local.removeSession("s1");                        // Alice's tab closed
		writer.markDirty(alice);
		writer.markDirty(alice);                          // and a renewal tick: nothing old is queued
		release.countDown();
		drain();

		assertThat(store.calls).containsExactly("put alice v1 s1", "remove alice s1");
	}

	@Test
	void aReconnectCancelsThePendingRemovalOfTheOldSession() throws InterruptedException {
		local.put(alice, state("alice", "old", 1));
		local.removeSession("old");
		local.put(alice, state("alice", "new", 2));       // the new session's update arrives first
		writer.markDirty(alice);
		drain();

		assertThat(store.calls).containsExactly("put alice v2 new");
	}

	@Test
	void onlyAParticipantThatRedisLostIsAnnouncedAgain() throws InterruptedException {
		local.put(alice, state("alice", "s1", 1));
		store.putResult = PutResult.NEW;                  // the first write: the controller already broadcast it
		writer.markDirty(alice);
		drain();
		assertThat(events.published).as("no duplicate broadcast on a first write").isEmpty();

		store.putResult = PutResult.REPLACED;             // a renewal
		writer.markDirty(alice);
		drain();
		assertThat(events.published).isEmpty();

		store.putResult = PutResult.NEW;                  // Redis lost it (reaped, or Redis restarted)
		writer.markDirty(alice);
		drain();
		assertThat(events.published).containsExactly("update alice v1");
	}

	@Test
	void aParticipantRemovedAndBackIsAFirstWriteAgain() throws InterruptedException {
		store.putResult = PutResult.NEW;
		local.put(alice, state("alice", "s1", 1));
		writer.markDirty(alice);
		drain();
		local.removeSession("s1");
		writer.markDirty(alice);
		drain();
		local.put(alice, state("alice", "s2", 2));        // a new tab session; the controller broadcasts it
		writer.markDirty(alice);
		drain();
		assertThat(events.published).isEmpty();
	}

	@Test
	void aFailedWriteIsSwallowedAndTheNextOneStillHappens() throws InterruptedException {
		store.failWith = new QueryTimeoutException("Redis timed out");
		local.put(alice, state("alice", "s1", 1));
		writer.markDirty(alice);
		eventually(() -> store.calls.size() == 1, "the failing put ran");

		store.failWith = null;
		writer.markDirty(alice);                          // the next renewal
		drain();
		assertThat(store.calls).containsExactly("put alice v1 s1", "put alice v1 s1");
	}

	@Test
	void shutdownRemovesThisInstancesParticipantsWithTheirSessions() throws InterruptedException {
		local.put(alice, state("alice", "s1", 3));
		local.put(new Key(doc, "bob"), state("bob", "s2", 1));
		writer.shutdown();

		assertThat(store.calls).containsExactlyInAnyOrder("remove alice s1", "remove bob s2");
		assertThat(local.keys()).isEmpty();
	}

	@Test
	void shutdownGivesUpAfterTheFirstFailure() throws InterruptedException {
		local.put(alice, state("alice", "s1", 3));
		local.put(new Key(doc, "bob"), state("bob", "s2", 1));
		store.failWith = new QueryTimeoutException("Redis timed out");
		writer.shutdown();
		assertThat(store.calls).hasSize(1);
	}

	@Test
	void markingAfterShutdownIsHarmless() throws InterruptedException {
		writer.shutdown();
		local.put(alice, state("alice", "s1", 1));
		writer.markDirty(alice);
		assertThat(store.calls).isEqualTo(List.of());
	}
}
