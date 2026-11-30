package io.github.impranav14.collab.crdt;

import static io.github.impranav14.collab.crdt.RgaApplyTests.del;
import static io.github.impranav14.collab.crdt.RgaApplyTests.ins;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Convergence: replicas that have accepted the same set of operations are identical, whatever
 * order the operations arrived in. Plain JUnit, no Spring.
 *
 * <p>The property checked everywhere is stronger than "replicas end up equal": a replica's state is
 * a function of the <em>set</em> of ops it has accepted, namely {@link TreeOracle#expected}. Two
 * replicas with the same set are then equal automatically.
 *
 * <p>What passing proves: no counterexample in the orders and histories tried. It is evidence, not
 * a proof that RGA converges for every possible history; the argument for that is in
 * {@code RgaDocument}'s class comment (and in docs/CRDT.md from increment 5).
 */
class ConvergenceTests {

	// --- exhaustive: every delivery order of small scenarios ----------------------------------

	/**
	 * Small, hand-checked scenarios: ops, expected text, and the number of dependency-respecting
	 * orders. Both numbers were worked out on paper, not by the code under test. The order count for a
	 * forest of dependencies is n! divided by the product of every subtree size; e.g. scenario 2 is
	 * A, then B, h→i and y→o in any interleaving: 5!/(2·2) = 30.
	 */
	static Stream<Arguments> scenarios() {
		var a = ins(1, "alice", OpId.HEAD, 'A');
		var b = ins(2, "alice", a.id(), 'B');

		// 1. The plan's example, plus Bob deleting B after seeing everything.
		var x = ins(3, "alice", a.id(), 'x');
		var y = ins(3, "bob", a.id(), 'y');
		var bobDeletesB = del(4, "bob", b.id());

		// 2. Two typed runs at the same spot.
		var h = ins(3, "alice", a.id(), 'H');
		var i = ins(4, "alice", h.id(), 'i');
		var yo1 = ins(3, "bob", a.id(), 'y');
		var yo2 = ins(4, "bob", yo1.id(), 'o');

		// 3. Bob types after B while Alice and Carol each delete B.
		var aliceDeletesB = del(3, "alice", b.id());
		var carolDeletesB = del(3, "carol", b.id());
		var z = ins(3, "bob", b.id(), 'z');

		// 4. A larger sibling with a two-level subtree; n must land after all of it.
		var p = ins(1, "a", OpId.HEAD, 'P');
		var s = ins(5, "a", p.id(), 's');
		var d = ins(6, "a", s.id(), 'd');
		var e = ins(7, "c", d.id(), 'e');
		var n = ins(4, "b", p.id(), 'n');

		// 5. Three replicas start typing on an empty document at once; then Bob deletes Alice's a.
		var ca = ins(1, "alice", OpId.HEAD, 'a');
		var cb = ins(1, "bob", OpId.HEAD, 'b');
		var cc = ins(1, "carol", OpId.HEAD, 'c');
		var ca2 = ins(2, "alice", ca.id(), '1');
		var cb2 = ins(2, "carol", cb.id(), '2');
		var bobDeletesA = del(3, "bob", ca.id());

		return Stream.of(
			Arguments.of("x and y between A and B, then B deleted", List.of(a, b, x, y, bobDeletesB), "Ayx", 12),
			Arguments.of("two typed runs at one spot", List.of(a, b, h, i, yo1, yo2), "AyoHiB", 30),
			Arguments.of("insert after an element two others delete", List.of(a, b, aliceDeletesB, carolDeletesB, z), "Az", 6),
			Arguments.of("larger sibling's whole subtree comes first", List.of(p, s, d, e, n), "Psden", 4),
			Arguments.of("three replicas at the document start", List.of(ca, cb, cc, ca2, cb2, bobDeletesA), "cb21", 120),
			Arguments.of("backward typing (see the anomaly test)", backwardTyping(), "[xayb]", 120));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("scenarios")
	void everyDependencyRespectingOrderGivesTheSameState(String name, List<Operation> ops, String expectedText,
		int expectedOrders) {
		var expected = TreeOracle.expected(ops);
		assertThat(TreeOracle.text(expected)).as("the oracle agrees with the hand-worked answer").isEqualTo(expectedText);

		List<List<Operation>> orders = DeliveryOrders.topologicalOrders(ops);
		assertThat(orders).as("number of dependency-respecting orders").hasSize(expectedOrders);
		assertThat(new HashSet<>(orders)).as("no order listed twice").hasSize(expectedOrders);

		for (List<Operation> order : orders) {
			var doc = new RgaDocument();
			Set<Operation> accepted = new LinkedHashSet<>();
			for (Operation op : order) {
				assertThat(doc.apply(op)).as("%s in order %s", op, order)
					.isInstanceOfAny(ApplyResult.Applied.class, ApplyResult.AlreadyDeleted.class);
				accepted.add(op);
				// Not only the end state: after every prefix, state = f(set accepted so far).
				assertMatchesOracle(doc, accepted, "order " + order);
			}
			// Re-deliver everything, backwards: nothing may change.
			for (Operation op : order.reversed()) {
				assertThat(doc.apply(op)).isInstanceOfAny(ApplyResult.Duplicate.class, ApplyResult.AlreadyDeleted.class);
			}
			assertMatchesOracle(doc, accepted, "after re-delivery of " + order);
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("scenarios")
	void everyArrivalOrderGivesTheSameStateWhenTheCallerRetries(String name, List<Operation> ops, String expectedText,
		int ignored) {
		var expected = TreeOracle.expected(ops);
		List<List<Operation>> arrivals = DeliveryOrders.permutations(ops);
		assertThat(new HashSet<>(arrivals)).as("n! distinct arrival orders").hasSize(factorial(ops.size()));
		for (List<Operation> arrival : arrivals) {
			var doc = new RgaDocument();
			List<Operation> stillHeld = DeliveryOrders.applyWithRetry(doc, arrival);

			assertThat(stillHeld).as("arrival %s", arrival).isEmpty();
			assertThat(doc.elements()).as("arrival %s", arrival).isEqualTo(expected);
			assertThat(doc.text()).isEqualTo(expectedText);
		}
	}

	// --- random: three replicas on a network that reorders and duplicates ----------------------

	/**
	 * Three replicas edit at random. Every op goes into each other replica's inbox (sometimes twice),
	 * and inboxes deliver in random order, so ops arrive late, early, out of order and duplicated.
	 * An op whose dependency hasn't arrived goes back into the inbox (D-022). After every step, each
	 * replica that changed must equal the oracle for exactly the ops it has accepted. At the end,
	 * every inbox is drained and all three must be identical.
	 */
	@Test
	void randomEditsOnAReorderingNetworkConverge() {
		Stats total = new Stats();
		for (long seed = 0; seed < 500; seed++) {
			var net = new Network(seed, "alice", "bob", "carol");
			for (int step = 0; step < 60; step++) {
				net.step();
			}
			net.drain();

			LocalReplica first = net.replicas.getFirst();
			for (LocalReplica r : net.replicas) {
				assertThat(net.accepted.get(r.replicaId())).as("seed %d: %s accepted every op", seed, r.replicaId())
					.containsExactlyInAnyOrderElementsOf(net.log);
				assertThat(r.elements()).as("seed %d: %s vs %s", seed, r.replicaId(), first.replicaId())
					.isEqualTo(first.elements());
			}
			total.add(net.stats, net.log);
		}
		// Guard against a vacuous pass: the runs must actually contain the hard cases.
		assertThat(total.retries).as("ops that arrived before their dependency").isGreaterThan(1_000);
		assertThat(total.alreadyPresent).as("deliveries answered Duplicate or AlreadyDeleted").isGreaterThan(1_000);
		assertThat(total.concurrentSiblings).as("parents with children from 2+ replicas").isGreaterThan(1_000);
		System.out.printf("ConvergenceTests: 500 seeds, %d ops, %d out-of-order retries, %d Duplicate/AlreadyDeleted, "
			+ "%d concurrent-sibling parents%n", total.ops, total.retries, total.alreadyPresent, total.concurrentSiblings);
	}

	// --- replay ---------------------------------------------------------------------------------

	/**
	 * Phase 4 rebuilds a document by replaying its log into a fresh replica. Creation order is a
	 * valid log order (every op is created after everything it depends on), so replay applies each
	 * op directly, and the result must equal the live replicas.
	 */
	@Test
	void replayingTheFullHistoryRebuildsTheSameDocument() {
		for (long seed = 0; seed < 100; seed++) {
			var net = new Network(seed, "alice", "bob", "carol");
			for (int step = 0; step < 60; step++) {
				net.step();
			}
			net.drain();

			var rebuilt = new RgaDocument();
			for (Operation op : net.log) {
				assertThat(rebuilt.apply(op)).as("seed %d: replaying %s", seed, op)
					.isInstanceOfAny(ApplyResult.Applied.class, ApplyResult.AlreadyDeleted.class);
			}
			assertThat(rebuilt.elements()).as("seed %d", seed).isEqualTo(net.replicas.getFirst().elements());
			assertThat(rebuilt.clock()).isEqualTo(net.replicas.getFirst().clock());
		}
	}

	@Test
	void aReplicaRebuiltFromHistoryCanKeepEditing() {
		var net = new Network(42, "alice", "bob", "carol");
		for (int step = 0; step < 60; step++) {
			net.step();
		}
		net.drain();

		// Dave joins late (or Alice reloads the page) and rebuilds from the history.
		var dave = new LocalReplica("dave");
		net.log.forEach(dave::apply);
		assertThat(dave.elements()).isEqualTo(net.replicas.getFirst().elements());

		long highest = net.log.stream().mapToLong(op -> op.id().lamport()).max().orElseThrow();
		Insert bang = dave.insert(0, '!');
		assertThat(bang.id()).isEqualTo(new OpId(highest + 1, "dave")); // above everything replayed
		for (LocalReplica r : net.replicas) {
			assertThat(r.apply(bang)).isEqualTo(new ApplyResult.Applied());
			assertThat(r.elements()).isEqualTo(dave.elements());
		}
	}

	// --- a known limitation ---------------------------------------------------------------------

	/**
	 * <b>Known RGA limitation: backward typing interleaves.</b> This test documents it rather than
	 * hiding it.
	 *
	 * <p>Typing forwards chains each character to the previous one, so concurrent runs stay whole
	 * ("[dogcat]"). But if a user keeps inserting at the <em>same</em> position (cursor placed
	 * before the last character each time, so the text grows leftwards), every character is a child
	 * of the same parent. Two users doing that concurrently produce siblings that sort purely by ID,
	 * and IDs from the two users alternate. Interleaving in sequence CRDTs is analysed in Kleppmann et
	 * al., "Interleaving anomalies in collaborative text editors" (PaPoC 2019).
	 *
	 * <p>Still a CRDT: both replicas agree, and no character is lost. The result is just not what
	 * either user would expect. Fixing it would change the insert rule; we accept it for a
	 * plain-text editor where forward typing is the normal case.
	 */
	@Test
	void backwardTypingFromTwoUsersInterleaves() {
		var alice = new LocalReplica("alice");
		var bob = new LocalReplica("bob");
		for (Insert op : alice.insertText(0, "[]")) {
			bob.apply(op);
		}
		// Each types two characters, always at position 1, so the text grows leftwards.
		List<Insert> fromAlice = List.of(alice.insert(1, 'b'), alice.insert(1, 'a'));
		List<Insert> fromBob = List.of(bob.insert(1, 'y'), bob.insert(1, 'x'));
		assertThat(alice.text()).isEqualTo("[ab]");
		assertThat(bob.text()).isEqualTo("[xy]");

		fromBob.forEach(alice::apply);
		fromAlice.forEach(bob::apply);

		assertThat(alice.elements()).isEqualTo(bob.elements()); // converged
		// Siblings of '[' by ID, largest first: (4,bob) x, (4,alice) a, (3,bob) y, (3,alice) b, (2,alice) ].
		assertThat(alice.text()).isEqualTo("[xayb]"); // not "[xyab]" or "[abxy]"
		assertThat(fromAlice.getLast().after()).isEqualTo(fromAlice.getFirst().after()); // siblings, not a chain
	}

	/** The same ops as {@link #backwardTypingFromTwoUsersInterleaves}, for the exhaustive tests. */
	private static List<Operation> backwardTyping() {
		var open = ins(1, "alice", OpId.HEAD, '[');
		var close = ins(2, "alice", open.id(), ']');
		return List.of(open, close,
			ins(3, "alice", open.id(), 'b'), ins(4, "alice", open.id(), 'a'),
			ins(3, "bob", open.id(), 'y'), ins(4, "bob", open.id(), 'x'));
	}

	// --- helpers ------------------------------------------------------------------------------

	private static int factorial(int n) {
		return n <= 1 ? 1 : n * factorial(n - 1);
	}

	/** State is a function of the accepted set: elements, text, length and clock all follow from it. */
	private static void assertMatchesOracle(RgaDocument doc, Collection<Operation> accepted, String context) {
		assertMatches(doc.elements(), doc.text(), doc.visibleLength(), doc.clock(), accepted, context);
	}

	private static void assertMatchesOracle(LocalReplica r, Collection<Operation> accepted, String context) {
		assertMatches(r.elements(), r.text(), r.visibleLength(), r.clock(), accepted, context);
	}

	private static void assertMatches(List<RgaDocument.Element> elements, String text, int visibleLength, long clock,
		Collection<Operation> accepted, String context) {
		var expected = TreeOracle.expected(accepted);
		assertThat(elements).as(context).isEqualTo(expected);
		assertThat(text).as(context).isEqualTo(TreeOracle.text(expected));
		assertThat(visibleLength).as(context).isEqualTo((int) expected.stream().filter(e -> !e.deleted()).count());
		long highest = accepted.stream().mapToLong(op -> op.id().lamport()).max().orElse(0);
		assertThat(clock).as("%s: clock = highest accepted Lamport value (I5)", context).isEqualTo(highest);
	}

	/** Counters that show a random run actually exercised the hard cases. */
	private static final class Stats {
		long ops;
		long retries;
		long alreadyPresent;
		long concurrentSiblings;

		void add(Stats run, List<Operation> log) {
			ops += log.size();
			retries += run.retries;
			alreadyPresent += run.alreadyPresent;
			Map<OpId, Set<String>> childAuthors = new HashMap<>();
			for (Operation op : log) {
				if (op instanceof Insert insert) {
					childAuthors.computeIfAbsent(insert.after(), _ -> new HashSet<>()).add(insert.id().replicaId());
				}
			}
			concurrentSiblings += childAuthors.values().stream().filter(authors -> authors.size() > 1).count();
		}
	}

	/**
	 * A simulated network of replicas. Single-threaded and seeded, so every run is reproducible:
	 * a failure message names the seed, and rerunning that seed replays the exact same history.
	 */
	private static final class Network {
		private static final int[] ALPHABET = {'a', 'b', 'c', ' ', 0x1F600};

		final Random random;
		final List<LocalReplica> replicas = new ArrayList<>();
		final Map<String, List<Operation>> inboxes = new LinkedHashMap<>();
		final Map<String, Set<Operation>> accepted = new HashMap<>();
		final List<Operation> log = new ArrayList<>(); // every op, in creation order
		final Stats stats = new Stats();
		private final long seed;

		Network(long seed, String... replicaIds) {
			this.seed = seed;
			this.random = new Random(seed);
			for (String id : replicaIds) {
				replicas.add(new LocalReplica(id));
				inboxes.put(id, new ArrayList<>());
				accepted.put(id, new LinkedHashSet<>());
			}
		}

		/** Half the time a replica edits, half the time one message is delivered. */
		void step() {
			if (random.nextBoolean() || !deliverOne()) {
				edit();
			}
		}

		private void edit() {
			LocalReplica r = replicas.get(random.nextInt(replicas.size()));
			List<Operation> ops = new ArrayList<>();
			if (r.visibleLength() > 0 && random.nextInt(3) == 0) {
				ops.add(r.delete(random.nextInt(r.visibleLength())));
			} else {
				StringBuilder text = new StringBuilder();
				for (int k = 1 + random.nextInt(3); k > 0; k--) {
					text.appendCodePoint(ALPHABET[random.nextInt(ALPHABET.length)]);
				}
				ops.addAll(r.insertText(random.nextInt(r.visibleLength() + 1), text.toString()));
			}
			log.addAll(ops);
			accepted.get(r.replicaId()).addAll(ops);
			assertMatchesOracle(r, accepted.get(r.replicaId()), context(r, "after local edit"));

			for (LocalReplica other : replicas) {
				if (other == r) {
					continue;
				}
				for (Operation op : ops) {
					inboxes.get(other.replicaId()).add(op);
					if (random.nextInt(10) == 0) {
						inboxes.get(other.replicaId()).add(op); // the network delivers it twice
					}
				}
			}
		}

		/** Delivers one message, chosen at random from all inboxes. Returns false if none are waiting. */
		boolean deliverOne() {
			List<LocalReplica> waiting = replicas.stream().filter(r -> !inboxes.get(r.replicaId()).isEmpty()).toList();
			if (waiting.isEmpty()) {
				return false;
			}
			LocalReplica r = waiting.get(random.nextInt(waiting.size()));
			List<Operation> inbox = inboxes.get(r.replicaId());
			Operation op = inbox.remove(random.nextInt(inbox.size()));

			switch (r.apply(op)) {
				case ApplyResult.Applied _ -> accepted.get(r.replicaId()).add(op);
				case ApplyResult.Duplicate _, ApplyResult.AlreadyDeleted _ -> {
					stats.alreadyPresent++;
					accepted.get(r.replicaId()).add(op);
				}
				case ApplyResult.MissingDependency _ -> {
					stats.retries++;
					inbox.add(op); // D-022: hold it and try again later
				}
				case ApplyResult.Invalid invalid -> fail("%s: %s was invalid: %s", context(r, "delivery"), op, invalid.reason());
			}
			assertMatchesOracle(r, accepted.get(r.replicaId()), context(r, "after delivering " + op));
			return true;
		}

		/** Delivers until every inbox is empty; every dependency exists somewhere, so this terminates. */
		void drain() {
			int deliveries = 0;
			while (deliverOne()) {
				if (++deliveries > 1_000_000) {
					fail("seed %d: inboxes never drained", seed);
				}
			}
		}

		private String context(LocalReplica r, String what) {
			return "seed " + seed + ", " + r.replicaId() + ", " + what;
		}
	}
}
