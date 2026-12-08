package io.github.impranav14.collab.realtime;

import static io.github.impranav14.collab.realtime.StompTestClient.nextBroadcast;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.realtime.Messages.Ack;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpResult;
import io.github.impranav14.collab.realtime.Messages.Reason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The STOMP contract end to end: real WebSocket clients against the running app (random port),
 * a real PostgreSQL behind it. Each client is a separate STOMP session, like a browser tab.
 */
@IntegrationTest
class StompMessagingTests {

	private static final AtomicInteger names = new AtomicInteger();
	private static final JsonMapper json = JsonMapper.builder().build();

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcClient jdbc;

	private final List<StompTestClient> clients = new ArrayList<>();
	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = jdbc.sql("INSERT INTO documents (title) VALUES ('stomp test') RETURNING id").query(UUID.class).single();
	}

	@AfterEach
	void cleanUp() {
		clients.forEach(StompTestClient::close);
		CommittedData.deleteAll(jdbc);
	}

	// --- connecting -----------------------------------------------------------------------------

	@ParameterizedTest(name = "replica-id = {0}")
	@NullSource
	@ValueSource(strings = {"", "a b", "ünï"})
	void aConnectionWithoutAValidReplicaIdIsRefusedAtTheHandshake(String replicaId) {
		// Spring's STOMP client: the connection fails, no session is ever established.
		assertThatThrownBy(() -> StompTestClient.attemptConnect(port, replicaId).get(10, TimeUnit.SECONDS))
			.isInstanceOf(ExecutionException.class);

		// The JDK's own WebSocket client shows exactly what the server said: HTTP 400, no upgrade.
		String query = replicaId == null ? ""
			: "?" + ReplicaHandshake.QUERY_PARAMETER + "=" + URLEncoder.encode(replicaId, StandardCharsets.UTF_8);
		Throwable failure = catchThrowable(() -> HttpClient.newHttpClient().newWebSocketBuilder()
			.buildAsync(URI.create("ws://localhost:" + port + "/ws" + query), new WebSocket.Listener() {
			})
			.get(10, TimeUnit.SECONDS));
		assertThat(failure).isInstanceOf(ExecutionException.class).cause().isInstanceOf(WebSocketHandshakeException.class);
		assertThat(((WebSocketHandshakeException) failure.getCause()).getResponse().statusCode()).isEqualTo(400);
	}

	// --- the happy path -------------------------------------------------------------------------

	@Test
	void aCommittedOpIsAckedToItsSenderAndBroadcastToEverySubscriber() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		StompTestClient bob = connect(name("bob"));
		BlockingQueue<JsonNode> aliceSees = alice.subscribe(doc);
		BlockingQueue<JsonNode> bobSees = bob.subscribe(doc);
		alice.sync(doc);
		bob.sync(doc);

		Insert h = new Insert(new OpId(1, a), OpId.HEAD, 'H');
		alice.send(doc, h);

		assertThat(alice.nextAck()).isEqualTo(new Ack(doc, List.of(OpResult.committed(OpIdMessage.from(h.id()), 1))));
		assertThat(nextBroadcast(bobSees)).isEqualTo(new Broadcast(1, OpMessage.from(h)));
		assertThat(nextBroadcast(aliceSees)).as("the sender gets the broadcast too").isEqualTo(new Broadcast(1, OpMessage.from(h)));
		// Bob got no ack for Alice's op: his next ack is the barrier's own.
		bob.sync(doc);
	}

	/** The JSON exactly as Spring's configured converter writes it, not just our test mapper. */
	@Test
	void theWireFormatMatchesTheContract() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		BlockingQueue<JsonNode> seen = alice.subscribe(doc);
		alice.sync(doc);

		alice.send(doc, new Insert(new OpId(1, a), OpId.HEAD, 'H'));

		assertThat(alice.nextAckJson()).isEqualTo(json.readTree("""
			{"documentId":"%s","results":[{"opId":{"lamport":1,"replica":"%s"},"status":"committed","seq":1}]}"""
			.formatted(doc, a)));
		assertThat(StompTestClient.next(seen, "broadcast")).isEqualTo(json.readTree("""
			{"seq":1,"op":{"type":"insert","id":{"lamport":1,"replica":"%s"},"after":null,"codePoint":72}}"""
			.formatted(a)));
	}

	@Test
	void aResendIsAnsweredDuplicateWithTheOriginalSeqAndIsNotBroadcastAgain() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		StompTestClient bob = connect(name("bob"));
		BlockingQueue<JsonNode> bobSees = bob.subscribe(doc);
		bob.sync(doc);
		Insert h = new Insert(new OpId(1, a), OpId.HEAD, 'H');

		alice.send(doc, h);
		assertThat(alice.nextAck().results()).containsExactly(OpResult.committed(OpIdMessage.from(h.id()), 1));
		alice.send(doc, h); // reply lost, client resends
		assertThat(alice.nextAck().results()).containsExactly(OpResult.duplicate(OpIdMessage.from(h.id()), 1));

		assertThat(nextBroadcast(bobSees).seq()).isEqualTo(1);
		bob.sync(doc); // anything published to Bob before this barrier has arrived by now
		assertThat(bobSees).as("no second broadcast for the duplicate").isEmpty();
	}

	// --- rejections -----------------------------------------------------------------------------

	@Test
	void eachOpInABatchGetsItsOwnResult() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		Insert h = new Insert(new OpId(1, a), OpId.HEAD, 'H');
		Insert afterAGhost = new Insert(new OpId(10, a), new OpId(9, "dave"), 'x');
		Insert i = new Insert(new OpId(2, a), h.id(), 'i');
		Insert forged = new Insert(i.id(), h.id(), 'Q');       // i's ID, another character
		Insert notMine = new Insert(new OpId(3, "someoneElse"), h.id(), '!');

		alice.send(doc, h, afterAGhost, i, forged, notMine);

		assertThat(alice.nextAck().results()).containsExactly(
			OpResult.committed(OpIdMessage.from(h.id()), 1),
			OpResult.rejected(OpIdMessage.from(afterAGhost.id()), Reason.MISSING_DEPENDENCY, "(9,dave)"),
			OpResult.committed(OpIdMessage.from(i.id()), 2),
			// Since Phase 7 (D-063) the op-ID lookup in the log runs before the in-memory check, so the
			// forgery is caught by the log's uniqueness rule; still "invalid", with that rule's wording.
			OpResult.rejected(OpIdMessage.from(forged.id()), Reason.INVALID,
				"op id (2," + a + ") is already used by a different op"),
			OpResult.rejected(OpIdMessage.from(notMine.id()), Reason.REPLICA_MISMATCH,
				"op belongs to replica someoneElse, this session is " + a));
	}

	@Test
	void opsForAnUnknownDocumentAreRejected() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		UUID unknown = UUID.randomUUID();
		Insert h = new Insert(new OpId(1, a), OpId.HEAD, 'H');

		alice.send(unknown, h);

		assertThat(alice.nextAck()).isEqualTo(new Ack(unknown, List.of(
			OpResult.rejected(OpIdMessage.from(h.id()), Reason.NO_SUCH_DOCUMENT, "document " + unknown + " does not exist"))));
	}

	/**
	 * Unreadable messages fail before the controller method runs. They must come back as a
	 * malformed rejection (without the exception handler, Spring only logs them and the client waits
	 * forever), and the connection must stay usable.
	 */
	@Test
	void anUnreadableMessageIsRejectedAndTheConnectionStaysUsable() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		String destination = "/app/docs/" + doc + "/ops";

		alice.sendRaw(destination, "{\"ops\":[{\"type\":\"update\"}]}");     // unknown op type
		assertMalformed(alice.nextAck(), doc);
		alice.sendRaw(destination, "this is not json");
		assertMalformed(alice.nextAck(), doc);
		alice.sendRaw("/app/docs/not-a-uuid/ops", "{\"ops\":[]}");         // bad document ID
		assertMalformed(alice.nextAck(), null);

		// A readable batch with one malformed op among valid ones: only that op is refused.
		alice.sendRaw(destination, """
			{"ops":[
			  {"type":"insert","id":{"lamport":1,"replica":"%1$s"},"after":null,"codePoint":72},
			  {"type":"insert","id":{"lamport":0,"replica":"%1$s"},"after":null,"codePoint":72},
			  {"type":"insert","id":{"lamport":2,"replica":"%1$s"},"after":{"lamport":1,"replica":"%1$s"},"codePoint":105}
			]}""".formatted(a));
		List<OpResult> results = alice.nextAck().results();
		assertThat(results).extracting(OpResult::status).containsExactly("committed", "rejected", "committed");
		assertThat(results.get(1).reason()).isEqualTo(Reason.MALFORMED);
		assertThat(alice.isConnected()).isTrue();
	}

	/**
	 * A full browser batch: 400 ops in one SEND (about 47 KB) and an ack with 400 results back
	 * (about 30 KB). Both are above the servlet container's default 8 KiB WebSocket buffer, which
	 * closed the connection until StompConfig raised it (found by the Phase 5 testing pass).
	 */
	@Test
	void aFullBrowserBatchOf400OpsIsAcceptedAndAcknowledged() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		List<Insert> paste = new LocalReplica(a).insertText(0, "p".repeat(400));

		alice.send(doc, paste.toArray(io.github.impranav14.collab.crdt.Operation[]::new));

		List<OpResult> results = alice.nextAck().results();
		assertThat(results).hasSize(400).extracting(OpResult::status).containsOnly("committed");
		assertThat(results.getLast().seq()).isEqualTo(400L);
		assertThat(alice.isConnected()).isTrue();
	}

	// --- order and sessions ---------------------------------------------------------------------

	/**
	 * A client typing fast sends one SEND per keystroke without waiting for acks (pipelining).
	 * Each op depends on the one before, so if the server handled two of them out of order, the
	 * later one would be rejected as a missing dependency. All 100 must commit, in order, and a
	 * subscriber must see seqs 1..100 in order (setPreserveReceiveOrder / setPreservePublishOrder).
	 */
	@Test
	void pipelinedSendsAreHandledAndBroadcastInTheOrderSent() throws Exception {
		String a = name("alice");
		StompTestClient alice = connect(a);
		StompTestClient bob = connect(name("bob"));
		BlockingQueue<JsonNode> bobSees = bob.subscribe(doc);
		bob.sync(doc);

		List<Insert> typing = new LocalReplica(a).insertText(0, "x".repeat(100));
		for (Insert op : typing) {
			alice.send(doc, op);
		}

		for (int k = 0; k < typing.size(); k++) {
			assertThat(alice.nextAck().results()).as("ack %d", k)
				.containsExactly(OpResult.committed(OpIdMessage.from(typing.get(k).id()), k + 1));
		}
		for (int k = 0; k < typing.size(); k++) {
			assertThat(nextBroadcast(bobSees)).isEqualTo(new Broadcast(k + 1, OpMessage.from(typing.get(k))));
		}
	}

	@Test
	void aReconnectingTabTakesOverItsReplicaId() throws Exception {
		String a = name("alice");
		StompTestClient oldConnection = connect(a);
		StompTestClient newConnection = connect(a); // the same tab after a network drop
		Insert h = new Insert(new OpId(1, a), OpId.HEAD, 'H');
		Insert i = new Insert(new OpId(2, a), h.id(), 'i');

		newConnection.send(doc, h);
		assertThat(newConnection.nextAck().results()).containsExactly(OpResult.committed(OpIdMessage.from(h.id()), 1));

		oldConnection.send(doc, i);
		assertThat(oldConnection.nextAck().results()).extracting(OpResult::reason).containsExactly(Reason.SUPERSEDED_SESSION);
	}

	// --- helpers --------------------------------------------------------------------------------

	private StompTestClient connect(String replicaId) throws Exception {
		StompTestClient client = StompTestClient.connect(port, replicaId);
		clients.add(client);
		return client;
	}

	/** A fresh replica ID per use, so tests never share one. */
	private static String name(String base) {
		return base + names.incrementAndGet();
	}

	private static void assertMalformed(Ack ack, UUID expectedDocument) {
		assertThat(ack.documentId()).isEqualTo(expectedDocument);
		assertThat(ack.results()).hasSize(1);
		assertThat(ack.results().getFirst().status()).isEqualTo("rejected");
		assertThat(ack.results().getFirst().reason()).isEqualTo(Reason.MALFORMED);
	}
}
