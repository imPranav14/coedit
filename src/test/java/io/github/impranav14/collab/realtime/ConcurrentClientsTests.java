package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.ApplyResult;
import io.github.impranav14.collab.crdt.CrdtInternals;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.crdt.RgaDocument;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.document.DocumentEditor;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * Several real STOMP clients editing one document at the same time (Phase 5 testing pass; 5a
 * increment 5). Each client keeps its own {@link LocalReplica}, sends its edits and applies every
 * broadcast, as the browser does.
 */
@IntegrationTest
class ConcurrentClientsTests {

	private static final AtomicInteger names = new AtomicInteger();

	@LocalServerPort
	private int port;

	@Autowired
	private DocumentEditor editor;

	@Autowired
	private JdbcClient jdbc;

	private final List<StompTestClient> clients = new ArrayList<>();
	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = jdbc.sql("INSERT INTO documents (title) VALUES ('concurrent') RETURNING id").query(UUID.class).single();
	}

	@AfterEach
	void cleanUp() {
		clients.forEach(StompTestClient::close);
		CommittedData.deleteAll(jdbc);
	}

	/** One client: its connection, its replica, and the seqs it has received so far, in order. */
	private static final class Client {
		final StompTestClient stomp;
		final BlockingQueue<JsonNode> broadcasts;
		final LocalReplica replica;
		final List<Long> received = new ArrayList<>();

		Client(StompTestClient stomp, BlockingQueue<JsonNode> broadcasts, LocalReplica replica) {
			this.stomp = stomp;
			this.broadcasts = broadcasts;
			this.replica = replica;
		}

		/** Applies every broadcast already received; own ops come back as duplicates. */
		void applyReceived() {
			for (JsonNode node = broadcasts.poll(); node != null; node = broadcasts.poll()) {
				apply(StompTestClient.toBroadcast(node));
			}
		}

		void apply(Broadcast broadcast) {
			ApplyResult result = replica.apply(broadcast.op().toOperation());
			assertThat(result).isInstanceOfAny(ApplyResult.Applied.class, ApplyResult.Duplicate.class,
				ApplyResult.AlreadyDeleted.class);
			received.add(broadcast.seq());
		}
	}

	/**
	 * Four clients, 25 rounds each, released together by a barrier every round so their edits
	 * really overlap: in each round every client applies what it has received, then types 1-3
	 * characters at a random spot or deletes one, and sends without waiting. At the end every client
	 * must have received seqs 1..N with no gap and in order, and every replica must equal a replay of
	 * the committed log, element by element.
	 */
	@Test
	void concurrentClientsConvergeWithTheServer() throws Exception {
		int clientCount = 4;
		int rounds = 25;
		List<Client> all = new ArrayList<>();
		for (int c = 0; c < clientCount; c++) {
			String id = "c" + c + "x" + names.incrementAndGet();
			StompTestClient stomp = StompTestClient.connect(port, id);
			clients.add(stomp);
			BlockingQueue<JsonNode> broadcasts = stomp.subscribe(doc);
			stomp.sync(doc);
			all.add(new Client(stomp, broadcasts, new LocalReplica(id)));
		}

		var round = new CyclicBarrier(clientCount);
		ExecutorService pool = Executors.newFixedThreadPool(clientCount);
		try {
			List<Future<Integer>> sentCounts = new ArrayList<>();
			for (int c = 0; c < clientCount; c++) {
				Client client = all.get(c);
				var random = new Random(c);
				sentCounts.add(pool.submit(() -> {
					int sent = 0;
					for (int r = 0; r < rounds; r++) {
						round.await(30, TimeUnit.SECONDS);
						client.applyReceived();
						List<Operation> ops = new ArrayList<>();
						int length = client.replica.visibleLength();
						if (length > 0 && random.nextInt(4) == 0) {
							ops.add(client.replica.delete(random.nextInt(length)));
						} else {
							// Half the inserts go to the very start, so clients often insert after the
							// same element (HEAD) in the same round: the concurrent-sibling case.
							int at = random.nextBoolean() ? 0 : random.nextInt(length + 1);
							ops.addAll(client.replica.insertText(at, "abc".substring(0, 1 + random.nextInt(3))));
						}
						client.stomp.send(doc, ops.toArray(Operation[]::new));
						sent += ops.size();
					}
					return sent;
				}));
			}
			int totalSent = 0;
			for (Future<Integer> count : sentCounts) {
				totalSent += count.get(60, TimeUnit.SECONDS);
			}

			// Every op is acknowledged as committed (no client ever refers to something it doesn't have).
			for (Client client : all) {
				for (int r = 0; r < rounds; r++) {
					assertThat(client.stomp.nextAck().results()).extracting(OpResult::status).containsOnly("committed");
				}
			}
			long lastSeq = editor.content(doc).lastSeq();
			assertThat(lastSeq).as("every op committed once").isEqualTo(totalSent);

			RgaDocument server = replayLog();
			for (Client client : all) {
				client.applyReceived();
				while (client.received.size() < lastSeq) {
					client.apply(StompTestClient.toBroadcast(StompTestClient.next(client.broadcasts, "broadcast")));
				}
				assertThat(client.received).as("%s: every seq once, in order", client.replica.replicaId())
					.containsExactlyElementsOf(LongStream.rangeClosed(1, lastSeq).boxed().toList());
				assertThat(CrdtInternals.elements(client.replica))
					.as("%s converged with the server", client.replica.replicaId())
					.isEqualTo(CrdtInternals.elements(server));
			}

			// Guard against a vacuous pass: inserts that share their parent with another client's
			// insert are the ones whose order the ID tie-break decides (D-021). (A first version
			// counted parents instead, and every insert at the start shares one parent, HEAD.)
			int tieBroken = insertsWithAnotherClientsSibling(server);
			assertThat(tieBroken).as("inserts ordered by the tie-break against another client's").isGreaterThanOrEqualTo(20);
			System.out.printf("ConcurrentClientsTests: %d clients, %d ops, %d inserts share a parent with another client's%n",
				clientCount, lastSeq, tieBroken);
		} finally {
			pool.shutdownNow();
		}
	}

	/**
	 * Measures a 10,000-character paste end to end: split into SENDs of 400 ops (the browser's
	 * batch size), one transaction per op on the server (D-044). On demand:
	 * {@code ./mvnw test -Dtest=ConcurrentClientsTests -Dpaste.measure=true}.
	 */
	@Test
	@EnabledIfSystemProperty(named = "paste.measure", matches = "true")
	void measureA10kCharacterPaste() throws Exception {
		String id = "paster" + names.incrementAndGet();
		StompTestClient stomp = StompTestClient.connect(port, id);
		clients.add(stomp);
		List<Insert> paste = new LocalReplica(id).insertText(0, "x".repeat(10_000));

		long start = System.nanoTime();
		for (int i = 0; i < paste.size(); i += 400) {
			stomp.send(doc, paste.subList(i, Math.min(i + 400, paste.size())).toArray(Operation[]::new));
		}
		int committed = 0;
		for (int batch = 0; batch < 25; batch++) {
			committed += (int) stomp.nextAck().results().stream().filter(r -> r.status().equals("committed")).count();
		}
		long millis = (System.nanoTime() - start) / 1_000_000;

		assertThat(committed).isEqualTo(10_000);
		System.out.printf("PASTE 10000 characters: all acks after %d ms (%.0f ops/s, one transaction per op)%n",
			millis, 10_000 * 1000.0 / millis);
	}

	private RgaDocument replayLog() {
		var replica = new RgaDocument();
		long after = 0;
		while (true) {
			DocumentEditor.LogPage page = editor.logAfter(doc, after, 1000);
			page.ops().forEach(entry -> replica.apply(entry.op()));
			if (page.ops().isEmpty()) {
				return replica;
			}
			after = page.ops().getLast().seq();
		}
	}

	/** Inserts whose parent also has a child inserted by a different client. */
	private static int insertsWithAnotherClientsSibling(RgaDocument doc) {
		Map<OpId, Set<String>> childAuthors = new HashMap<>();
		List<CrdtInternals.ElementView> elements = CrdtInternals.elementViews(doc);
		for (CrdtInternals.ElementView e : elements) {
			childAuthors.computeIfAbsent(e.after(), _ -> new HashSet<>()).add(e.id().replicaId());
		}
		return (int) elements.stream().filter(e -> childAuthors.get(e.after()).size() > 1).count();
	}
}
