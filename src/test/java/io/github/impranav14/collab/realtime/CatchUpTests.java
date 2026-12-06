package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.document.DocumentEditor;
import io.github.impranav14.collab.document.SubmitResult;
import io.github.impranav14.collab.realtime.Messages.OpResult;
import io.github.impranav14.collab.realtime.Messages.OpsPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;

/**
 * Opening a document and catching up after a reconnect (D-042, R-004), with a real STOMP client,
 * the real HTTP endpoint and a Java model of the client logic ({@link CatchUpModel}).
 *
 * <p>Deterministic: ops are committed in phases from the test thread, and STOMP barriers
 * ({@link StompTestClient#sync}) guarantee which broadcasts have arrived before each check.
 */
@IntegrationTest
class CatchUpTests {

	private static final AtomicInteger names = new AtomicInteger();

	@LocalServerPort
	private int port;

	@Autowired
	private RestTestClient http;

	@Autowired
	private DocumentEditor editor;

	@Autowired
	private JdbcClient jdbc;

	private final List<StompTestClient> clients = new ArrayList<>();
	private UUID doc;
	private LocalReplica writer;

	@BeforeEach
	void newDocument() {
		doc = jdbc.sql("INSERT INTO documents (title) VALUES ('catch-up') RETURNING id").query(UUID.class).single();
		writer = new LocalReplica("writer" + names.incrementAndGet());
	}

	@AfterEach
	void cleanUp() {
		clients.forEach(StompTestClient::close);
		CommittedData.deleteAll(jdbc);
	}

	/**
	 * The right order: subscribe, then fetch, then drain. Three phases of 10 ops each:
	 * A before the joiner subscribes (only in the fetch), B after it subscribed but before it
	 * fetched (in both: must be applied once), C after the fetch (only live).
	 */
	@Test
	void subscribeThenFetchThenDrainSeesEveryOpExactlyOnce() throws Exception {
		commitTyping(10);                                        // A: seq 1..10

		StompTestClient joiner = connect("joiner");
		BlockingQueue<JsonNode> live = joiner.subscribe(doc);    // 1. subscribe (buffering starts)
		joiner.sync(doc);                                        //    the subscription is active

		commitTyping(10);                                        // B: seq 11..20, live AND in the fetch
		joiner.sync(doc);                                        //    B's broadcasts have arrived

		var model = new CatchUpModel();
		model.catchUp(this::page);                               // 2. fetch everything: 1..20
		int ignored = model.drain(live);                         // 3. drain the buffer: 11..20 again
		assertThat(ignored).as("B ops seen live and in the fetch, applied once").isEqualTo(10);

		commitTyping(10);                                        // C: seq 21..30, live only
		joiner.sync(doc);
		model.drain(live);

		assertThat(model.appliedSeqs()).containsExactlyElementsOf(seqs(1, 30));
		assertThat(model.waitingFor()).isZero();
		assertThat(model.text()).isEqualTo(editor.content(doc).text());
	}

	/**
	 * The wrong order (fetch, then subscribe) silently loses the ops committed in between: nobody
	 * announces them to this client again. The client can only notice when a later op arrives with
	 * a seq beyond lastSeq + 1, and must then catch up from its lastSeq.
	 */
	@Test
	void fetchingBeforeSubscribingLosesOpsUntilAGapIsNoticedAndFilled() throws Exception {
		commitTyping(10);                                        // seq 1..10
		var model = new CatchUpModel();
		model.catchUp(this::page);                               // fetch first: 1..10

		commitTyping(10);                                        // seq 11..20: committed in between

		StompTestClient joiner = connect("joiner");
		BlockingQueue<JsonNode> live = joiner.subscribe(doc);    // subscribe too late
		joiner.sync(doc);
		commitTyping(10);                                        // seq 21..30, live
		joiner.sync(doc);
		model.drain(live);

		assertThat(model.appliedSeqs()).as("stuck after 10: 11..20 were never announced to it")
			.containsExactlyElementsOf(seqs(1, 10));
		assertThat(model.waitingFor()).as("21..30 are held behind the gap").isEqualTo(11);

		model.catchUp(this::page);                               // gap noticed: fetch after lastSeq = 10
		assertThat(model.appliedSeqs()).containsExactlyElementsOf(seqs(1, 30));
		assertThat(model.text()).isEqualTo(editor.content(doc).text());
	}

	/**
	 * A reconnect: Alice was live, lost her connection while others kept editing, and had one op
	 * whose ack she never saw (it may or may not have been committed) plus one typed while offline.
	 * On reconnect she subscribes, catches up from her lastSeq and resends both: each is answered
	 * committed or duplicate, and every op ends up in the log exactly once.
	 */
	@Test
	void aReconnectingClientCatchesUpAndItsResendsAreSafe() throws Exception {
		String a = "alice" + names.incrementAndGet();
		var alice = new LocalReplica(a);
		var model = new CatchUpModel();

		StompTestClient first = connect(a);
		BlockingQueue<JsonNode> live = first.subscribe(doc);
		first.sync(doc);
		List<Insert> hi = alice.insertText(0, "Hi");
		first.send(doc, hi.toArray(Operation[]::new));
		assertThat(first.nextAck().results()).extracting(OpResult::status).containsExactly("committed", "committed");
		first.sync(doc);
		model.drain(live);
		assertThat(model.lastSeq()).isEqualTo(2);

		Insert bang = alice.insert(2, '!');
		first.send(doc, bang);       // sent, but the connection drops before she reads the ack
		first.close();
		commitTyping(5);             // others keep editing while she is away
		Insert question = alice.insert(3, '?'); // typed while offline: never sent

		StompTestClient second = connect(a);                     // same tab, same replica ID
		BlockingQueue<JsonNode> liveAgain = second.subscribe(doc);
		second.sync(doc);
		model.catchUp(this::page);                               // everything after seq 2
		second.send(doc, bang, question);                        // resend all unacknowledged ops
		List<OpResult> results = second.nextAck().results();
		assertThat(results).extracting(OpResult::status).allMatch(s -> s.equals("committed") || s.equals("duplicate"));
		second.sync(doc);
		model.drain(liveAgain);

		long total = editor.content(doc).lastSeq();
		assertThat(total).as("2 + 1 + 5 + 1 ops, none twice").isEqualTo(9);
		assertThat(model.appliedSeqs()).containsExactlyElementsOf(seqs(1, 9));
		assertThat(model.text()).isEqualTo(editor.content(doc).text()).contains("Hi!?");
		for (Insert op : List.of(bang, question)) {
			long copies = jdbc.sql("SELECT count(*) FROM document_ops WHERE document_id = :doc"
					+ " AND lamport = :l AND replica_id = :r")
				.param("doc", doc).param("l", op.id().lamport()).param("r", op.id().replicaId())
				.query(Long.class).single();
			assertThat(copies).as("%s stored once", op).isEqualTo(1);
		}
	}

	// --- helpers --------------------------------------------------------------------------------

	/** Another user types {@code count} characters at the end; each op is committed before returning. */
	private void commitTyping(int count) {
		for (Insert op : writer.insertText(writer.visibleLength(), "w".repeat(count))) {
			assertThat(editor.submit(doc, op)).isInstanceOf(SubmitResult.Committed.class);
		}
	}

	private OpsPage page(long afterSeq) {
		return http.get().uri("/api/documents/" + doc + "/ops?afterSeq=" + afterSeq + "&limit=7").exchange()
			.expectStatus().isOk()
			.expectBody(OpsPage.class).returnResult().getResponseBody();
	}

	private StompTestClient connect(String replicaId) throws Exception {
		StompTestClient client = StompTestClient.connect(port, replicaId);
		clients.add(client);
		return client;
	}

	private static List<Long> seqs(long from, long to) {
		return LongStream.rangeClosed(from, to).boxed().toList();
	}
}
