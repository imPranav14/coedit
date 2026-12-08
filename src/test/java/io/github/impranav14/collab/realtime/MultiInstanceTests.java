package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.CollabEditorApplication;
import io.github.impranav14.collab.TestcontainersConfiguration;
import io.github.impranav14.collab.crdt.CrdtInternals;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.crdt.RgaDocument;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.document.DocumentEditor;
import io.github.impranav14.collab.document.SubmitResult;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpResult;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * Two (sometimes three) complete app instances in one JVM, sharing one PostgreSQL and one Redis,
 * each on its own port, exactly as two processes would (docs/MULTI-INSTANCE.md). Clients are real
 * STOMP connections to one instance each.
 *
 * <p>Also pays two Phase 4 debts that one instance can't show: the op-ID lookup must happen under
 * the row lock (M7), and replay must read one snapshot (M5).
 */
class MultiInstanceTests {

	private static final AtomicInteger names = new AtomicInteger();

	private static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.7-alpine");
	private static final GenericContainer<?> redis =
		new GenericContainer<>(TestcontainersConfiguration.REDIS_IMAGE).withExposedPorts(6379);

	private static ConfigurableApplicationContext a;
	private static ConfigurableApplicationContext b;

	private final List<StompTestClient> clients = new ArrayList<>();

	@BeforeAll
	static void startInstances() {
		postgres.start();
		redis.start();
		a = startInstance();
		b = startInstance();
	}

	@AfterAll
	static void stopInstances() {
		if (b != null) {
			b.close();
		}
		if (a != null) {
			a.close();
		}
		redis.stop();
		postgres.stop();
	}

	/** One more instance against the shared containers; short presence timings so expiry is quick. */
	private static ConfigurableApplicationContext startInstance() {
		return new SpringApplicationBuilder(CollabEditorApplication.class).run(
			"--spring.datasource.url=" + postgres.getJdbcUrl(),
			"--spring.datasource.username=" + postgres.getUsername(),
			"--spring.datasource.password=" + postgres.getPassword(),
			"--spring.data.redis.host=" + redis.getHost(),
			"--spring.data.redis.port=" + redis.getMappedPort(6379),
			"--server.port=0",
			"--collab.presence.lease=2s",
			"--collab.presence.renew-interval=500ms",
			"--collab.presence.reap-interval=250ms");
	}

	private static int port(ConfigurableApplicationContext instance) {
		return instance.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
	}

	private static DocumentEditor editor(ConfigurableApplicationContext instance) {
		return instance.getBean(DocumentEditor.class);
	}

	private static UUID newDocument() {
		return a.getBean(JdbcClient.class).sql("INSERT INTO documents (title) VALUES ('multi') RETURNING id")
			.query(UUID.class).single();
	}

	@AfterEach
	void cleanUp() {
		clients.forEach(StompTestClient::close);
		CommittedData.deleteAll(a.getBean(JdbcClient.class));
	}

	private StompTestClient connect(ConfigurableApplicationContext instance, String replicaId) throws Exception {
		StompTestClient client = StompTestClient.connect(port(instance), replicaId);
		clients.add(client);
		return client;
	}

	private static String newName(String prefix) {
		return prefix + names.incrementAndGet();
	}

	private static String presenceTopic(UUID doc) {
		return "/topic/docs/" + doc + "/presence";
	}

	private static void sendPresence(StompTestClient client, UUID doc, long version, String name) {
		client.sendRaw("/app/docs/" + doc + "/presence", """
			{"version": %d, "name": "%s", "caret": {"id": null, "bias": "after"}}""".formatted(version, name));
	}

	/**
	 * Waits until messages flow from {@code from} to {@code to} through Redis: an instance subscribes
	 * to the channel in the background after starting, so the first messages could otherwise be
	 * published before anyone listens. Uses a presence update on a throwaway document as the probe.
	 */
	private void awaitRelay(ConfigurableApplicationContext from, ConfigurableApplicationContext to) throws Exception {
		UUID probe = UUID.randomUUID();
		StompTestClient listener = connect(to, newName("listener"));
		BlockingQueue<JsonNode> heard = listener.subscribeTo(presenceTopic(probe));
		listener.sync(probe);
		StompTestClient speaker = connect(from, newName("speaker"));
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		for (long version = 1; System.nanoTime() < deadline; version++) {
			sendPresence(speaker, probe, version, "probe");
			if (heard.poll(200, TimeUnit.MILLISECONDS) != null) {
				return;
			}
		}
		throw new AssertionError("no relay between the instances within 20 s");
	}

	@Test
	void anOpCommittedOnOneInstanceReachesTheOtherAndCanBeBuiltOn() throws Exception {
		awaitRelay(a, b);
		awaitRelay(b, a);
		UUID doc = newDocument();
		String aliceId = newName("alice");
		String bobId = newName("bob");
		StompTestClient alice = connect(a, aliceId);
		StompTestClient bob = connect(b, bobId);
		BlockingQueue<JsonNode> aliceSees = alice.subscribe(doc);
		BlockingQueue<JsonNode> bobSees = bob.subscribe(doc);
		alice.sync(doc);
		bob.sync(doc);

		LocalReplica aliceReplica = new LocalReplica(aliceId);
		alice.send(doc, aliceReplica.insert(0, 'H'));
		assertThat(alice.nextAck().results()).extracting(OpResult::status).containsExactly("committed");

		Broadcast atBob = StompTestClient.nextBroadcast(bobSees);
		assertThat(atBob.seq()).as("relayed from A to B").isEqualTo(1);

		// Bob builds on Alice's character. B's cache has never seen it: submit must catch up from the
		// log under the row lock (D-063), or this would be rejected as a missing dependency.
		LocalReplica bobReplica = new LocalReplica(bobId);
		bobReplica.apply(atBob.op().toOperation());
		bob.send(doc, bobReplica.insert(1, 'i'));
		OpResult bobsResult = bob.nextAck().results().getFirst();
		assertThat(bobsResult.status()).as("built on another instance's op").isEqualTo("committed");
		assertThat(bobsResult.seq()).isEqualTo(2);

		assertThat(StompTestClient.nextBroadcast(aliceSees).seq()).isEqualTo(1);
		assertThat(StompTestClient.nextBroadcast(aliceSees).seq()).as("relayed from B to A").isEqualTo(2);
		assertThat(editor(a).content(doc).text()).isEqualTo("Hi");
		assertThat(editor(b).content(doc).text()).isEqualTo("Hi");
	}

	/** One client of the convergence test: a replica fed with every broadcast, applied in seq order. */
	private static final class Participant {
		final StompTestClient stomp;
		final LocalReplica replica;
		final BlockingQueue<JsonNode> broadcasts;
		final Map<Long, Operation> received = new HashMap<>();
		long applied;
		int duplicates;

		Participant(StompTestClient stomp, String replicaId, UUID doc) throws InterruptedException {
			this.stomp = stomp;
			this.replica = new LocalReplica(replicaId);
			this.broadcasts = stomp.subscribe(doc);
			stomp.sync(doc);
		}

		/** Receives until it holds seqs 1..upTo, then applies them in seq order. */
		void catchUpTo(long upTo) throws InterruptedException {
			while (received.size() < upTo) {
				Broadcast broadcast = StompTestClient.nextBroadcast(broadcasts);
				if (received.put(broadcast.seq(), broadcast.op().toOperation()) != null) {
					duplicates++;
				}
			}
			for (long seq = applied + 1; seq <= upTo; seq++) {
				replica.apply(received.get(seq));
				applied = seq;
			}
		}
	}

	@Test
	void clientsOnBothInstancesTypingAtOnceConvergeWithTheLog() throws Exception {
		awaitRelay(a, b);
		awaitRelay(b, a);
		UUID doc = newDocument();
		List<Participant> participants = new ArrayList<>();
		for (ConfigurableApplicationContext instance : List.of(a, a, b, b)) {
			String id = newName("p");
			participants.add(new Participant(connect(instance, id), id, doc));
		}
		Random random = new Random(7);
		int rounds = 20;
		CyclicBarrier barrier = new CyclicBarrier(participants.size());
		ExecutorService pool = Executors.newFixedThreadPool(participants.size());
		try {
			long committed = 0;
			for (int round = 0; round < rounds; round++) {
				List<Future<String>> results = new ArrayList<>();
				for (Participant p : participants) {
					int position = random.nextInt(p.replica.visibleLength() + 1);
					char ch = (char) ('a' + random.nextInt(26));
					results.add(pool.submit(() -> {
						barrier.await(10, TimeUnit.SECONDS);    // all four submit at the same moment
						p.stomp.send(doc, p.replica.insert(position, ch));
						return p.stomp.nextAck().results().getFirst().status();
					}));
				}
				for (Future<String> result : results) {
					assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo("committed");
				}
				committed += participants.size();
				for (Participant p : participants) {
					p.catchUpTo(committed);
				}
			}
		} finally {
			pool.shutdownNow();
		}

		RgaDocument fromLog = new RgaDocument();
		editor(a).logAfter(doc, 0, 1000).ops().forEach(entry -> fromLog.apply(entry.op()));
		for (Participant p : participants) {
			assertThat(p.duplicates).as("every seq reaches every client once").isZero();
			assertThat(CrdtInternals.elements(p.replica)).as("client converges with the log").isEqualTo(CrdtInternals.elements(fromLog));
		}
		assertThat(editor(a).content(doc).text()).isEqualTo(fromLog.text());
		assertThat(editor(b).content(doc).text()).isEqualTo(fromLog.text());
		assertThat(fromLog.visibleLength()).isEqualTo(rounds * participants.size());
	}

	/** M7 (Phase 4 debt): the op-ID lookup must run under the row lock, or both instances see "new". */
	@Test
	void theSameOpSubmittedOnBothInstancesAtOnceIsCommittedExactlyOnce() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			for (int round = 0; round < 25; round++) {
				UUID doc = newDocument();
				Insert op = new Insert(new OpId(1, "twice"), OpId.HEAD, 'x');
				CyclicBarrier barrier = new CyclicBarrier(2);
				Future<SubmitResult> onA = pool.submit(() -> {
					barrier.await(10, TimeUnit.SECONDS);
					return editor(a).submit(doc, op);
				});
				Future<SubmitResult> onB = pool.submit(() -> {
					barrier.await(10, TimeUnit.SECONDS);
					return editor(b).submit(doc, op);
				});
				assertThat(List.of(onA.get(20, TimeUnit.SECONDS), onB.get(20, TimeUnit.SECONDS)))
					.as("round %d", round)
					.containsExactlyInAnyOrder(new SubmitResult.Committed(1), new SubmitResult.Duplicate(1));
			}
		} finally {
			pool.shutdownNow();
		}
	}

	/** M5 (Phase 4 debt): replay must read last_seq and the rows from one snapshot. */
	@Test
	void loadingOnOneInstanceWhileTheOtherCommitsNeverSeesAnInconsistentLog() throws Exception {
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			for (int round = 0; round < 10; round++) {
				UUID doc = newDocument();
				AtomicBoolean writing = new AtomicBoolean(true);
				AtomicInteger written = new AtomicInteger();
				Future<?> writer = pool.submit(() -> {
					LocalReplica w = new LocalReplica("w" + UUID.randomUUID().toString().substring(0, 8));
					for (int i = 0; i < 300; i++) {
						editor(a).submit(doc, w.insert(w.visibleLength(), 'x'));
						written.incrementAndGet();
					}
					writing.set(false);
				});
				while (written.get() < 20) {
					Thread.sleep(1);
				}
				int loads = 0;
				while (writing.get()) {
					editor(b).content(doc);        // the first call replays (loads) while A commits
					loads++;
				}
				writer.get(30, TimeUnit.SECONDS);
				assertThat(loads).isPositive();
				assertThat(editor(b).content(doc).text()).isEqualTo("x".repeat(300));
			}
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void presenceCrossesInstances() throws Exception {
		awaitRelay(a, b);
		UUID doc = UUID.randomUUID();
		String aliceId = newName("alice");
		StompTestClient alice = connect(a, aliceId);
		StompTestClient bob = connect(b, newName("bob"));
		BlockingQueue<JsonNode> bobSees = bob.subscribeTo(presenceTopic(doc));
		bob.sync(doc);

		sendPresence(alice, doc, 3, "Alice");
		JsonNode update = StompTestClient.next(bobSees, "Alice's update on B");
		assertThat(update.get("type").asString()).isEqualTo("update");
		assertThat(update.get("replicaId").asString()).isEqualTo(aliceId);

		alice.close();
		JsonNode left = StompTestClient.next(bobSees, "Alice leaving, seen on B");
		assertThat(left.get("type").asString()).isEqualTo("left");
		assertThat(left.get("version").asLong()).isEqualTo(3);
	}

	/**
	 * Redis paused (a partition): edits still commit, the other instance's clients don't hear about
	 * them live, but the log has them; afterwards live delivery resumes. Note that a paused Redis may
	 * deliver a publish late rather than lose it (the command can sit in a socket buffer), so the test
	 * only asserts it didn't arrive during the pause.
	 */
	@Test
	void whilePubSubIsDownEditsCommitAndTheLogHasThemThenLiveDeliveryResumes() throws Exception {
		awaitRelay(a, b);
		UUID doc = newDocument();
		String aliceId = newName("alice");
		StompTestClient alice = connect(a, aliceId);
		StompTestClient bob = connect(b, newName("bob"));
		BlockingQueue<JsonNode> bobSees = bob.subscribe(doc);
		bob.sync(doc);
		LocalReplica aliceReplica = new LocalReplica(aliceId);

		redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
		try {
			alice.send(doc, aliceReplica.insert(0, 'x'));
			assertThat(alice.nextAck().results().getFirst().status()).isEqualTo("committed");
			assertThat(bobSees.poll(1, TimeUnit.SECONDS)).as("nothing reaches B while Redis is down").isNull();
			assertThat(editor(b).content(doc).text()).as("but the log has it").isEqualTo("x");
		} finally {
			redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
		}

		awaitRelay(a, b);
		alice.send(doc, aliceReplica.insert(1, 'y'));
		assertThat(alice.nextAck().results().getFirst().seq()).isEqualTo(2);
		long seen;
		do {
			seen = StompTestClient.nextBroadcast(bobSees).seq();  // seq 1 may arrive late, or never
		} while (seen != 2);
	}

	/**
	 * An instance goes away while the others carry on, and a new one starts: its users are announced
	 * as gone on the other instances, and the new instance (empty cache) builds on the existing log.
	 */
	@Test
	void anInstanceCanLeaveAndANewOneJoinWhileTheOthersCarryOn() throws Exception {
		UUID doc = newDocument();
		String aliceId = newName("alice");
		StompTestClient alice = connect(a, aliceId);
		BlockingQueue<JsonNode> alicePresence = alice.subscribeTo(presenceTopic(doc));
		BlockingQueue<JsonNode> aliceOps = alice.subscribe(doc);
		alice.sync(doc);
		LocalReplica aliceReplica = new LocalReplica(aliceId);
		Operation h = aliceReplica.insert(0, 'H');
		alice.send(doc, h);
		alice.nextAck();
		StompTestClient.nextBroadcast(aliceOps);

		ConfigurableApplicationContext c = startInstance();
		try {
			awaitRelay(c, a);
			String carolId = newName("carol");
			StompTestClient carol = StompTestClient.connect(port(c), carolId);
			sendPresence(carol, doc, 1, "Carol");
			assertThat(StompTestClient.next(alicePresence, "Carol (on C) seen on A").get("replicaId").asString()).isEqualTo(carolId);
		} finally {
			c.close();                                             // instance C shuts down with Carol connected
		}
		JsonNode left = StompTestClient.next(alicePresence, "Carol gone, seen on A");
		assertThat(left.get("type").asString()).isEqualTo("left");

		ConfigurableApplicationContext d = startInstance();        // a fresh instance: nothing cached
		try {
			awaitRelay(d, a);
			String daveId = newName("dave");
			StompTestClient dave = StompTestClient.connect(port(d), daveId);
			LocalReplica daveReplica = new LocalReplica(daveId);
			daveReplica.apply(h);
			dave.send(doc, daveReplica.insert(1, 'i'));
			assertThat(dave.nextAck().results().getFirst().status()).isEqualTo("committed");
			assertThat(StompTestClient.nextBroadcast(aliceOps).seq()).as("D's op relayed to A").isEqualTo(2);
			dave.close();
		} finally {
			d.close();
		}
		assertThat(editor(a).content(doc).text()).isEqualTo("Hi");
	}
}
