package io.github.impranav14.collab.crdt;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Golden test cases shared by the Java engine and its JavaScript port (D-053, R-002).
 *
 * <p>This test computes every case with the Java engine and checks that the committed file
 * {@code src/test/resources/crdt-fixtures.json} is exactly that. The JS tests
 * ({@code src/test/js/rga.test.mjs}) replay the same file against {@code static/js/rga.js} and must
 * get the same result at every step. So if the two engines ever disagree, one side's tests fail.
 *
 * <p>After an intended change to the engine, regenerate with
 * {@code ./mvnw test -Dtest=SharedFixturesTests -Dfixtures.write=true}, review the diff, commit it.
 *
 * <p>Each case: a list of steps {@code {op, result}} applied in order to a fresh replica (the op in
 * the wire JSON shape of docs/MESSAGING.md; the result as {@code status} plus {@code missing} or
 * {@code reason}), then the final elements, text, visible length and clock.
 */
class SharedFixturesTests {

	private static final Path FILE = Path.of("src/test/resources/crdt-fixtures.json");
	private static final JsonMapper json = JsonMapper.builder().build();

	@Test
	void theCommittedFixturesAreWhatTheJavaEngineProduces() throws IOException {
		String generated = generate();
		if (Boolean.getBoolean("fixtures.write")) {
			Files.createDirectories(FILE.getParent());
			Files.writeString(FILE, generated, StandardCharsets.UTF_8);
		}
		assertThat(Files.exists(FILE)).as("%s exists (generate it with -Dfixtures.write=true)", FILE).isTrue();
		assertThat(Files.readString(FILE, StandardCharsets.UTF_8).replace("\r\n", "\n"))
			.as("%s is out of date: regenerate with -Dfixtures.write=true and review the diff", FILE)
			.isEqualTo(generated);
	}

	static String generate() {
		List<String> cases = new ArrayList<>();
		handPicked(cases);
		for (long seed = 0; seed < 12; seed++) {
			cases.add(randomHistory(seed));
		}
		return "{\"version\":1,\"cases\":[\n" + String.join(",\n", cases) + "\n]}\n";
	}

	// --- hand-picked cases: each pins one rule ----------------------------------------------------

	private static void handPicked(List<String> cases) {
		var a = ins(1, "alice", OpId.HEAD, 'A');
		var b = ins(2, "alice", a.id(), 'B');
		var x = ins(3, "alice", a.id(), 'x');
		var y = ins(3, "bob", a.id(), 'y');
		cases.add(caseOf("concurrent inserts at one spot, own first", List.of(a, b, x, y)));
		cases.add(caseOf("concurrent inserts at one spot, other first", List.of(a, b, y, x)));

		cases.add(caseOf("uppercase replica IDs sort before lowercase",
			List.of(ins(1, "Bob", OpId.HEAD, 'B'), ins(1, "alice", OpId.HEAD, 'a'))));

		var p = ins(1, "a", OpId.HEAD, 'P');
		var s = ins(5, "a", p.id(), 's');
		var d = ins(6, "a", s.id(), 'd');
		var e = ins(7, "c", d.id(), 'e');
		var n = ins(4, "b", p.id(), 'n');
		cases.add(caseOf("a larger sibling's whole subtree comes first", List.of(p, n, s, d, e)));

		var open = ins(1, "alice", OpId.HEAD, '[');
		var close = ins(2, "alice", open.id(), ']');
		cases.add(caseOf("backward typing interleaves", List.of(open, close,
			ins(3, "alice", open.id(), 'b'), ins(4, "alice", open.id(), 'a'),
			ins(3, "bob", open.id(), 'y'), ins(4, "bob", open.id(), 'x'))));

		var deleteB = del(3, "alice", b.id());
		cases.add(caseOf("every outcome", List.of(
			ins(3, "bob", b.id(), 'z'),                 // missing-dependency: B not here yet
			a, b,
			ins(3, "bob", b.id(), 'z'),                 // applied now
			b,                                          // duplicate
			ins(2, "alice", a.id(), 'Q'),               // invalid: B's ID, another character
			ins(2, "alice", OpId.HEAD, 'B'),            // invalid: B's ID, another parent
			deleteB,                                    // applied
			deleteB,                                    // already-deleted (re-delivery)
			del(9, "carol", b.id()),                    // already-deleted (concurrent second delete)
			del(10, "bob", deleteB.id()),               // missing-dependency: a delete's ID is no element
			del(11, "bob", new OpId(8, "nobody")))));   // missing-dependency: unknown target

		cases.add(caseOf("code points outside the BMP are one element", List.of(
			ins(1, "u", OpId.HEAD, "😀".codePointAt(0)), ins(2, "u", new OpId(1, "u"), 'é'),
			ins(3, "u", new OpId(2, "u"), 0x10FFFF), ins(4, "u", new OpId(3, "u"), 0),
			del(5, "u", new OpId(1, "u")))));

		cases.add(caseOf("the largest Lamport value", List.of(
			ins(OpId.MAX_LAMPORT - 1, "a", OpId.HEAD, 'a'),
			ins(OpId.MAX_LAMPORT, "b", new OpId(OpId.MAX_LAMPORT - 1, "a"), 'b'))));
	}

	// --- random cases: real multi-replica histories, delivered out of order ------------------------

	/**
	 * A history from the Phase 3 network simulation, delivered to one replica in a shuffled order
	 * with duplicates and forged copies mixed in. An op that is missing a dependency goes to the
	 * back of the queue and is tried again later, so every outcome appears and is recorded.
	 */
	private static String randomHistory(long seed) {
		var net = new ConvergenceTests.Network(seed, "alice", "Bob", "carol_9");
		for (int step = 0; step < 40; step++) {
			net.step();
		}
		net.drain();

		var random = new Random(seed);
		List<Operation> arrivals = new ArrayList<>(net.log);
		for (Operation op : net.log) {
			if (random.nextInt(8) == 0) {
				arrivals.add(op);                                    // duplicate
			}
			if (op instanceof Insert insert && random.nextInt(15) == 0) {
				arrivals.add(new Insert(insert.id(), insert.after(), insert.codePoint() == 'Q' ? 'R' : 'Q')); // forged
			}
		}
		Collections.shuffle(arrivals, random);
		Deque<Operation> queue = new ArrayDeque<>(arrivals);
		List<Operation> deliveries = new ArrayList<>();
		var probe = new RgaDocument();
		while (!queue.isEmpty()) {
			Operation op = queue.removeFirst();
			deliveries.add(op);
			if (probe.apply(op) instanceof ApplyResult.MissingDependency) {
				queue.addLast(op);
			}
		}
		return caseOf("random history, seed " + seed, deliveries);
	}

	// --- writing a case ---------------------------------------------------------------------------

	private static String caseOf(String name, List<Operation> deliveries) {
		var doc = new RgaDocument();
		ObjectNode root = json.createObjectNode();
		root.put("name", name);
		ArrayNode steps = root.putArray("steps");
		for (Operation op : deliveries) {
			ObjectNode step = steps.addObject();
			step.set("op", wire(op));
			step.set("result", result(doc.apply(op)));
		}
		ObjectNode end = root.putObject("final");
		ArrayNode elements = end.putArray("elements");
		for (CrdtInternals.ElementView element : CrdtInternals.elementViews(doc)) {
			ObjectNode e = elements.addObject();
			e.set("id", id(element.id()));
			e.set("after", element.after().isHead() ? json.nullNode() : id(element.after()));
			e.put("codePoint", element.codePoint());
			e.put("deleted", element.deleted());
		}
		end.put("text", doc.text());
		end.put("visibleLength", doc.visibleLength());
		end.put("clock", doc.clock());
		return json.writeValueAsString(root);
	}

	/** The wire JSON shape of docs/MESSAGING.md. */
	private static ObjectNode wire(Operation op) {
		ObjectNode node = json.createObjectNode();
		switch (op) {
			case Insert insert -> {
				node.put("type", "insert");
				node.set("id", id(insert.id()));
				node.set("after", insert.after().isHead() ? json.nullNode() : id(insert.after()));
				node.put("codePoint", insert.codePoint());
			}
			case Delete delete -> {
				node.put("type", "delete");
				node.set("id", id(delete.id()));
				node.set("target", id(delete.target()));
			}
		}
		return node;
	}

	private static ObjectNode result(ApplyResult result) {
		ObjectNode node = json.createObjectNode();
		switch (result) {
			case ApplyResult.Applied _ -> node.put("status", "applied");
			case ApplyResult.Duplicate _ -> node.put("status", "duplicate");
			case ApplyResult.AlreadyDeleted _ -> node.put("status", "already-deleted");
			case ApplyResult.MissingDependency missing -> {
				node.put("status", "missing-dependency");
				node.set("missing", id(missing.missing()));
			}
			case ApplyResult.Invalid invalid -> {
				node.put("status", "invalid");
				node.put("reason", invalid.reason());
			}
		}
		return node;
	}

	private static ObjectNode id(OpId id) {
		ObjectNode node = json.createObjectNode();
		node.put("lamport", id.lamport());
		node.put("replica", id.replicaId());
		return node;
	}

	private static Insert ins(long lamport, String replica, OpId after, int codePoint) {
		return new Insert(new OpId(lamport, replica), after, codePoint);
	}

	private static Delete del(long lamport, String replica, OpId target) {
		return new Delete(new OpId(lamport, replica), target);
	}
}
