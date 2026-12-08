package io.github.impranav14.collab.presence;

import static io.github.impranav14.collab.presence.PresenceFakes.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.impranav14.collab.cluster.InstanceId;
import io.github.impranav14.collab.presence.LocalPresence.Key;
import io.github.impranav14.collab.presence.PresenceStore.Reaped;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

/** Renew, reap and disconnect handling of {@link PresenceMaintenance}, called directly (no timers). */
class PresenceMaintenanceTests {

	private final UUID doc = UUID.randomUUID();
	private final UUID otherDoc = UUID.randomUUID();

	private LocalPresence local;
	private PresenceFakes.Store store;
	private PresenceFakes.Events events;
	private PresenceFakes.Writer writer;
	private PresenceMaintenance maintenance;

	@BeforeEach
	void setUp() {
		local = new LocalPresence(new InstanceId());
		store = new PresenceFakes.Store();
		events = new PresenceFakes.Events();
		writer = new PresenceFakes.Writer(local);
		maintenance = new PresenceMaintenance(local, writer, store, events, PresenceFakes.PROPERTIES);
	}

	private static SessionDisconnectEvent disconnect(String sessionId) {
		return new SessionDisconnectEvent(new Object(), MessageBuilder.withPayload(new byte[0]).build(), sessionId,
			CloseStatus.NORMAL);
	}

	@Test
	void renewMarksEveryLocalParticipant() {
		local.put(new Key(doc, "a"), state("a", "s1", 1));
		local.put(new Key(otherDoc, "a"), state("a", "s1", 1));
		maintenance.renewAll();
		assertThat(writer.marked).containsExactlyInAnyOrder(new Key(doc, "a"), new Key(otherDoc, "a"));
	}

	@Test
	void reapAnnouncesTheGoneAndPutsBackWhoIsStillConnectedHere() {
		local.put(new Key(doc, "here"), state("here", "s1", 4));
		store.reapResults.add(List.of(
			new Reaped(doc, "here", state("here", "s1", 4)),
			new Reaped(doc, "gone", state("gone", "s9", 7))));

		maintenance.reapExpired();

		assertThat(events.published).as("a lapsed lease: left without a version").containsExactly("left gone null");
		assertThat(writer.marked).containsExactly(new Key(doc, "here"));
	}

	@Test
	void reapKeepsGoingWhileBatchesAreFullAndStopsAtTheCap() {
		store.reapResults.add(reaped(PresenceMaintenance.REAP_BATCH));
		store.reapResults.add(reaped(PresenceMaintenance.REAP_BATCH));
		store.reapResults.add(reaped(5));
		maintenance.reapExpired();
		assertThat(store.reapCalls).isEqualTo(3);
		assertThat(events.published).hasSize(2 * PresenceMaintenance.REAP_BATCH + 5);

		store.reapCalls = 0;
		for (int i = 0; i < 20; i++) {
			store.reapResults.add(reaped(PresenceMaintenance.REAP_BATCH));
		}
		maintenance.reapExpired();
		assertThat(store.reapCalls).as("one pass is bounded; the next pass continues").isEqualTo(10);
	}

	private List<Reaped> reaped(int n) {
		List<Reaped> list = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			list.add(new Reaped(doc, "r" + UUID.randomUUID(), null));
		}
		return list;
	}

	@Test
	void aFailingReapOrRenewNeverThrows() {
		// A task given to scheduleWithFixedDelay is cancelled for good if it throws once.
		store.failWith = new QueryTimeoutException("Redis timed out");
		assertThatCode(maintenance::reapExpired).doesNotThrowAnyException();
		assertThatCode(maintenance::renewAll).doesNotThrowAnyException();
	}

	@Test
	void aDisconnectRemovesThatSessionsEntriesInEveryDocumentAndAnnouncesThemWithTheirVersion() {
		local.put(new Key(doc, "a"), state("a", "s1", 3));
		local.put(new Key(otherDoc, "a"), state("a", "s1", 5));
		local.put(new Key(doc, "b"), state("b", "s2", 1));

		maintenance.onDisconnect(disconnect("s1"));

		assertThat(events.published).containsExactlyInAnyOrder("left a 3", "left a 5");
		assertThat(writer.marked).containsExactlyInAnyOrder(new Key(doc, "a"), new Key(otherDoc, "a"));
		assertThat(local.keys()).containsExactly(new Key(doc, "b"));
	}

	@Test
	void aSupersededSessionsDisconnectLeavesTheNewSessionAlone() {
		Key a = new Key(doc, "a");
		local.put(a, state("a", "old", 3));
		local.put(a, state("a", "new", 4));               // the reconnected tab's first update
		maintenance.onDisconnect(disconnect("old"));

		assertThat(events.published).isEmpty();
		assertThat(local.get(a).sessionId()).isEqualTo("new");
		assertThat(local.takeDeparted(a)).isNull();
	}
}
