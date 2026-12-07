package io.github.impranav14.collab.presence;

import static io.github.impranav14.collab.presence.PresenceFakes.eventually;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.presence.PresenceMessages.Anchor;
import io.github.impranav14.collab.presence.PresenceMessages.Bias;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import io.github.impranav14.collab.realtime.StompTestClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Presence when things go wrong (docs/PRESENCE.md §7), with short timings so expiry and heartbeats
 * happen within seconds. A separate Spring context (different properties), so it has its own
 * containers and pausing its Redis affects no other test class.
 *
 * <p>A Redis outage is simulated by <b>pausing</b> the Redis container (docker pause): connections
 * stay open but nothing answers, as in a network partition, and the data survives the unpause.
 */
@IntegrationTest
@TestPropertySource(properties = {
	"collab.presence.lease=2s",
	"collab.presence.renew-interval=500ms",
	"collab.presence.reap-interval=250ms",
	"collab.stomp.heartbeat=1s",
})
class PresenceFailureTests {

	private static final AtomicInteger names = new AtomicInteger();
	private static final JsonMapper json = JsonMapper.builder().build();

	@LocalServerPort
	private int port;

	@Autowired
	private RestTestClient http;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private PresenceStore store;

	@Autowired
	private GenericContainer<?> redis;

	private final List<StompTestClient> clients = new ArrayList<>();
	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = jdbc.sql("INSERT INTO documents (title) VALUES ('presence failures') RETURNING id").query(UUID.class).single();
	}

	@AfterEach
	void cleanUp() {
		resumeRedis();
		clients.forEach(StompTestClient::close);
		CommittedData.deleteAll(jdbc);
	}

	private StompTestClient connect(String replicaId) throws Exception {
		StompTestClient client = StompTestClient.connect(port, replicaId);
		clients.add(client);
		return client;
	}

	private BlockingQueue<JsonNode> watch(StompTestClient client) throws InterruptedException {
		BlockingQueue<JsonNode> queue = client.subscribeTo(PresenceEvents.topic(doc));
		client.sync(doc);
		return queue;
	}

	private void sendPresence(StompTestClient client, long version, String name) {
		client.sendRaw("/app/docs/" + doc + "/presence", """
			{"version": %d, "name": "%s", "caret": {"id": null, "bias": "after"}}""".formatted(version, name));
	}

	private void pauseRedis() {
		redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
	}

	private void resumeRedis() {
		var state = redis.getDockerClient().inspectContainerCmd(redis.getContainerId()).exec().getState();
		if (Boolean.TRUE.equals(state.getPaused())) {
			redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
		}
	}

	private int snapshotStatus() {
		return http.get().uri("/api/documents/{id}/presence", doc).exchange()
			.returnResult(String.class).getStatus().value();
	}

	private JsonNode snapshot() {
		return json.readTree(http.get().uri("/api/documents/{id}/presence", doc).exchange()
			.expectStatus().isOk().returnResult(String.class).getResponseBody());
	}

	/** Every message in the queue right now and arriving within {@code millis}. */
	private static List<JsonNode> drain(BlockingQueue<JsonNode> queue, long millis) throws InterruptedException {
		List<JsonNode> all = new ArrayList<>();
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
		JsonNode node;
		while ((node = queue.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) != null) {
			all.add(node);
		}
		return all;
	}

	@Test
	void whileRedisIsDownEditsAndLivePresenceWorkAndPresenceHealsAfterwards() throws Exception {
		String aliceId = "alice" + names.incrementAndGet();
		StompTestClient alice = connect(aliceId);
		BlockingQueue<JsonNode> bobSees = watch(connect("bob" + names.incrementAndGet()));
		sendPresence(alice, 1, "Alice");
		StompTestClient.next(bobSees, "Alice's update");
		eventually(() -> snapshot().get("participants").size() == 1, "Alice stored");

		pauseRedis();
		try {
			// Edits never touch Redis: an op is committed and acked as usual.
			var replica = new LocalReplica(aliceId);
			long start = System.nanoTime();
			alice.send(doc, replica.insert(0, 'x'));
			JsonNode ack = alice.nextAckJson();
			long ackMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertThat(ack.get("results").get(0).get("status").asString()).isEqualTo("committed");
			assertThat(ackMillis).as("ack not slowed by Redis (500 ms timeouts would show)").isLessThan(400);

			// Live presence still reaches everyone on this instance.
			sendPresence(alice, 2, "Alice (Redis down)");
			assertThat(StompTestClient.next(bobSees, "update during the outage").get("version").asLong()).isEqualTo(2);

			// The snapshot can't be served; health shows it, readiness doesn't.
			assertThat(snapshotStatus()).isEqualTo(503);
			http.get().uri("/actuator/health").exchange().expectStatus().isEqualTo(503);
			http.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();

			Thread.sleep(2_500); // longer than the 2 s lease: Alice's lease is past by Redis's clock
		} finally {
			resumeRedis();
		}

		// Healing: the reaper finds Alice's lapsed lease but she is still connected here, so she is
		// put back (not announced as gone), and renewals rewrite her latest state.
		eventually(() -> snapshotStatus() == 200 && snapshot().get("participants").size() == 1
			&& snapshot().get("participants").get(0).get("version").asLong() == 2, "Alice's v2 back in Redis");
		List<JsonNode> later = drain(bobSees, 1_500);
		assertThat(later).as("no 'left' for a participant who never left")
			.noneMatch(event -> "left".equals(event.get("type").asString()));
	}

	@Test
	void anEntryNobodyRenewsIsReapedAndAnnouncedWithoutAVersion() throws Exception {
		BlockingQueue<JsonNode> bobSees = watch(connect("bob" + names.incrementAndGet()));
		// As if written by an instance that has since crashed: in Redis, but not connected here.
		store.put(doc, new StoredPresence("ghost", "dead-session", "dead-instance", 3, "Ghost",
			new Anchor(null, Bias.AFTER), null), Duration.ofSeconds(1));

		JsonNode left = StompTestClient.next(bobSees, "the ghost reaped");
		assertThat(left.get("type").asString()).isEqualTo("left");
		assertThat(left.get("replicaId").asString()).isEqualTo("ghost");
		assertThat(left.has("version")).as("a lapsed lease carries no version").isFalse();
		assertThat(snapshot().get("participants")).isEmpty();
	}

	/**
	 * A client that promises heartbeats and then goes silent, like a laptop whose lid was closed: the
	 * connection never closes by itself. Raw STOMP frames over the JDK's WebSocket client, so nothing
	 * sends heartbeats behind the test's back.
	 */
	@Test
	void aSilentClientIsDisconnectedByHeartbeatsAndLeaves() throws Exception {
		BlockingQueue<JsonNode> bobSees = watch(connect("bob" + names.incrementAndGet()));
		String silentId = "silent" + names.incrementAndGet();
		BlockingQueue<String> frames = new LinkedBlockingQueue<>();
		CompletableFuture<Integer> closed = new CompletableFuture<>();
		WebSocket socket = HttpClient.newHttpClient().newWebSocketBuilder()
			.buildAsync(URI.create("ws://localhost:" + port + "/ws?replicaId=" + silentId), new WebSocket.Listener() {
				@Override
				public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
					frames.add(data.toString());
					webSocket.request(1);
					return null;
				}

				@Override
				public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
					closed.complete(statusCode);
					return null;
				}
			}).get(10, TimeUnit.SECONDS);

		// "heart-beat:1000,0": I will send something every second; I don't need the server's.
		socket.sendText("CONNECT\naccept-version:1.2\nhost:localhost\nheart-beat:1000,0\n\n\u0000", true).get();
		assertThat(frames.poll(10, TimeUnit.SECONDS)).startsWith("CONNECTED");
		socket.sendText("SEND\ndestination:/app/docs/" + doc + "/presence\ncontent-type:application/json\n\n"
			+ "{\"version\": 1, \"name\": \"Silent\", \"caret\": {\"id\": null, \"bias\": \"after\"}}\u0000", true).get();
		assertThat(StompTestClient.next(bobSees, "the silent client's update").get("replicaId").asString()).isEqualTo(silentId);
		long silentSince = System.nanoTime();

		JsonNode left = StompTestClient.next(bobSees, "the silent client leaving");
		long graceMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - silentSince);
		assertThat(left.get("type").asString()).isEqualTo("left");
		assertThat(left.get("replicaId").asString()).isEqualTo(silentId);
		assertThat(left.get("version").asLong()).as("a closed session is a clean leave").isEqualTo(1);
		assertThat(closed.get(5, TimeUnit.SECONDS)).as("the server closed the WebSocket").isNotNull();
		System.out.printf("heartbeat grace: silent client (1 s heartbeat) disconnected and announced after %d ms%n", graceMillis);
		assertThat(graceMillis).as("detected within a few heartbeat intervals").isBetween(1_000L, 8_000L);
	}
}
