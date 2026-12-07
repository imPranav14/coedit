package io.github.impranav14.collab.presence;

import static io.github.impranav14.collab.presence.PresenceFakes.eventually;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.realtime.StompTestClient;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Presence end to end over STOMP with real clients (docs/PRESENCE.md §3–4): live updates, what the
 * server drops, the join snapshot, and leaving. Real Redis behind it.
 */
@IntegrationTest
class PresenceStompTests {

	private static final AtomicInteger names = new AtomicInteger();
	private static final JsonMapper json = JsonMapper.builder().build();

	@LocalServerPort
	private int port;

	@Autowired
	private RestTestClient http;

	private final List<StompTestClient> clients = new ArrayList<>();
	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = UUID.randomUUID(); // presence doesn't check that the document exists (Phase 9)
	}

	@AfterEach
	void closeClients() {
		clients.forEach(StompTestClient::close);
	}

	private StompTestClient connect(String replicaId) throws Exception {
		StompTestClient client = StompTestClient.connect(port, replicaId);
		clients.add(client);
		return client;
	}

	private static String newReplicaId(String name) {
		return name + names.incrementAndGet();
	}

	/** Subscribes to the document's presence topic, with a barrier so the subscription is in place. */
	private BlockingQueue<JsonNode> watch(StompTestClient client) throws InterruptedException {
		BlockingQueue<JsonNode> queue = client.subscribeTo(PresenceEvents.topic(doc));
		client.sync(doc);
		return queue;
	}

	private void sendPresence(StompTestClient client, long version, String name) {
		client.sendRaw("/app/docs/" + doc + "/presence", """
			{"version": %d, "name": "%s", "caret": {"id": null, "bias": "after"}}""".formatted(version, name));
	}

	private JsonNode snapshot() {
		return json.readTree(http.get().uri("/api/documents/{id}/presence", doc).exchange()
			.expectStatus().isOk()
			.returnResult(String.class).getResponseBody());
	}

	@Test
	void anUpdateReachesEveryoneWithoutTheServerSideFields() throws Exception {
		String aliceId = newReplicaId("alice");
		StompTestClient alice = connect(aliceId);
		BlockingQueue<JsonNode> bobSees = watch(connect(newReplicaId("bob")));

		alice.sendRaw("/app/docs/" + doc + "/presence", """
			{"version": 1, "name": "Alice", "caret": {"id": {"lamport": 3, "replica": "x"}, "bias": "after"},
			 "selection": {"start": {"id": {"lamport": 1, "replica": "x"}, "bias": "before"},
			               "end": {"id": {"lamport": 3, "replica": "x"}, "bias": "after"}}}""");

		JsonNode event = StompTestClient.next(bobSees, "Alice's update");
		assertThat(event.get("type").asString()).isEqualTo("update");
		assertThat(event.get("replicaId").asString()).as("taken from the connection, not the body").isEqualTo(aliceId);
		assertThat(event.get("version").asLong()).isEqualTo(1);
		assertThat(event.get("name").asString()).isEqualTo("Alice");
		assertThat(event.get("selection").get("start").get("bias").asString()).isEqualTo("before");
		assertThat(event.has("sessionId")).isFalse();
		assertThat(event.has("instanceId")).isFalse();
	}

	@Test
	void aJoinerGetsTheSnapshotFromRedis() throws Exception {
		String aliceId = newReplicaId("alice");
		StompTestClient alice = connect(aliceId);
		BlockingQueue<JsonNode> aliceSees = watch(alice);
		sendPresence(alice, 4, "Alice");
		StompTestClient.next(aliceSees, "own update (broadcast to everyone, the sender too)");

		eventually(() -> snapshot().get("participants").size() == 1, "the writer has stored Alice");
		JsonNode participant = snapshot().get("participants").get(0);
		assertThat(participant.get("type").asString()).isEqualTo("update");
		assertThat(participant.get("replicaId").asString()).isEqualTo(aliceId);
		assertThat(participant.get("version").asLong()).isEqualTo(4);
		assertThat(snapshot().get("documentId").asString()).isEqualTo(doc.toString());
	}

	@Test
	void invalidStaleAndUnreadableUpdatesAreDroppedSilently() throws Exception {
		StompTestClient alice = connect(newReplicaId("alice"));
		BlockingQueue<JsonNode> bobSees = watch(connect(newReplicaId("bob")));
		sendPresence(alice, 3, "Alice");
		assertThat(StompTestClient.next(bobSees, "v3").get("version").asLong()).isEqualTo(3);

		sendPresence(alice, 2, "Alice (stale)");
		sendPresence(alice, 9, "");                                     // blank name
		alice.sendRaw("/app/docs/" + doc + "/presence", "{not json");
		alice.sendRaw("/app/docs/not-a-uuid/presence", "{}");
		sendPresence(alice, 5, "Alice again");

		// One session's frames are handled in order and each receiver gets messages in publication
		// order, so if any dropped update had been broadcast, it would arrive before v5.
		JsonNode next = StompTestClient.next(bobSees, "the next update");
		assertThat(next.get("version").asLong()).isEqualTo(5);
		assertThat(next.get("name").asString()).isEqualTo("Alice again");
		assertThat(alice.isConnected()).as("bad presence never costs the connection").isTrue();
	}

	@Test
	void aCleanDisconnectIsAnnouncedWithTheLastVersionAndLeavesRedis() throws Exception {
		String aliceId = newReplicaId("alice");
		StompTestClient alice = connect(aliceId);
		BlockingQueue<JsonNode> bobSees = watch(connect(newReplicaId("bob")));
		sendPresence(alice, 7, "Alice");
		StompTestClient.next(bobSees, "Alice's update");
		eventually(() -> snapshot().get("participants").size() == 1, "Alice stored");

		alice.close();

		JsonNode left = StompTestClient.next(bobSees, "Alice leaving");
		assertThat(left.get("type").asString()).isEqualTo("left");
		assertThat(left.get("replicaId").asString()).isEqualTo(aliceId);
		assertThat(left.get("version").asLong()).isEqualTo(7);
		eventually(() -> snapshot().get("participants").isEmpty(), "Alice removed from Redis");
	}

	@Test
	void onlyTheNewestSessionOfAReplicaCountsAndTheOldOnesExitIsNotALeave() throws Exception {
		String aliceId = newReplicaId("alice");
		StompTestClient oldTab = connect(aliceId);
		StompTestClient newTab = connect(aliceId);                    // a reconnect: newest session wins
		BlockingQueue<JsonNode> bobSees = watch(connect(newReplicaId("bob")));

		sendPresence(oldTab, 10, "from the superseded session");
		sendPresence(newTab, 1, "Alice");
		JsonNode first = StompTestClient.next(bobSees, "the new session's update");
		assertThat(first.get("name").asString()).isEqualTo("Alice");

		oldTab.close();
		// Negative check with a bounded wait: the unit test (PresenceMaintenanceTests) proves the rule
		// deterministically; this checks the wiring.
		assertThat(bobSees.poll(1, TimeUnit.SECONDS)).as("no 'left' for Alice: her new session owns the entry").isNull();
		eventually(() -> snapshot().get("participants").size() == 1, "Alice still stored");
		assertThat(snapshot().get("participants").get(0).get("name").asString()).isEqualTo("Alice");
	}
}
