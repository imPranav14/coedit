package io.github.impranav14.collab.crdt;

import static io.github.impranav14.collab.crdt.RgaApplyTests.A;
import static io.github.impranav14.collab.crdt.RgaApplyTests.B;
import static io.github.impranav14.collab.crdt.RgaApplyTests.applied;
import static io.github.impranav14.collab.crdt.RgaApplyTests.del;
import static io.github.impranav14.collab.crdt.RgaApplyTests.ins;
import static io.github.impranav14.collab.crdt.RgaApplyTests.snapshot;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.crdt.ApplyResult.AlreadyDeleted;
import io.github.impranav14.collab.crdt.ApplyResult.Applied;
import io.github.impranav14.collab.crdt.ApplyResult.Duplicate;
import io.github.impranav14.collab.crdt.ApplyResult.Invalid;
import io.github.impranav14.collab.crdt.ApplyResult.MissingDependency;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@link RgaDocument#check}: the answer {@code apply} would give, with no change (D-030).
 * The Phase 4 server checks an op before committing it and applies it only after the commit.
 * Two properties: check changes nothing, and check always agrees with the apply that follows.
 */
class RgaCheckTests {

	/** Every outcome, each on a fresh replica holding "AB" (and, for one case, a deleted B). */
	static Stream<Arguments> everyOutcome() {
		Supplier<RgaDocument> ab = () -> applied(A, B);
		Supplier<RgaDocument> aDeletedB = () -> applied(A, B, del(3, "alice", B.id()));
		return Stream.of(
			Arguments.of("new insert", ab, ins(3, "bob", A.id(), 'y'), new Applied()),
			Arguments.of("new insert at the start", ab, ins(3, "bob", OpId.HEAD, 'Z'), new Applied()),
			Arguments.of("re-delivered insert", ab, B, new Duplicate()),
			Arguments.of("same ID, different character", ab, ins(2, "alice", A.id(), 'Q'), new Invalid("")),
			Arguments.of("insert after an unknown element", ab, ins(10, "bob", new OpId(9, "dave"), 'x'),
				new MissingDependency(new OpId(9, "dave"))),
			Arguments.of("new delete", ab, del(3, "bob", B.id()), new Applied()),
			Arguments.of("delete of a deleted element", aDeletedB, del(4, "bob", B.id()), new AlreadyDeleted()),
			Arguments.of("re-delivered delete", aDeletedB, del(3, "alice", B.id()), new AlreadyDeleted()),
			Arguments.of("delete of an unknown element", ab, del(10, "bob", new OpId(9, "dave")),
				new MissingDependency(new OpId(9, "dave"))),
			Arguments.of("delete aimed at a delete's ID", aDeletedB, del(5, "bob", new OpId(3, "alice")),
				new MissingDependency(new OpId(3, "alice"))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("everyOutcome")
	void checkAnswersWithoutChangingAnythingAndApplyAgrees(String name, Supplier<RgaDocument> fresh, Operation op,
		ApplyResult expected) {
		RgaDocument doc = fresh.get();
		var before = snapshot(doc);

		ApplyResult checked = doc.check(op);
		assertSameOutcome(checked, expected);
		assertThat(snapshot(doc)).as("check changed nothing, clock included").isEqualTo(before);
		assertThat(doc.check(op)).as("asking twice gives the same answer").isEqualTo(checked);

		assertThat(doc.apply(op)).as("apply agrees with check").isEqualTo(checked);
	}

	/**
	 * The property over real histories: three replicas edit on the simulated network from
	 * {@link ConvergenceTests}, and their full log is then delivered to a fresh replica in a random
	 * order, with duplicates and forged ops mixed in. Before every apply: check must change nothing
	 * and must give the answer the apply then gives. Counters make sure every outcome occurred.
	 */
	@Test
	void checkAlwaysAgreesWithApplyOnRandomHistories() {
		Map<Class<?>, Integer> seen = new HashMap<>();
		for (long seed = 0; seed < 300; seed++) {
			var net = new ConvergenceTests.Network(seed, "alice", "bob", "carol");
			for (int step = 0; step < 60; step++) {
				net.step();
			}
			net.drain();

			var random = new Random(seed);
			List<Operation> arrivals = new ArrayList<>(net.log);
			for (Operation op : net.log) {
				if (random.nextInt(10) == 0) {
					arrivals.add(op); // delivered twice
				}
			}
			Collections.shuffle(arrivals, random);
			// A forged copy (same ID, different character) arrives somewhere after the genuine op.
			// If it came first, it would win and the genuine op would be the Invalid one: the
			// engine cannot know which is real; first come, first applied. On the server the log
			// decides (the first committed wins, D-031).
			for (Operation op : net.log) {
				if (op instanceof Insert insert && random.nextInt(20) == 0) {
					int genuineAt = arrivals.indexOf(insert);
					arrivals.add(genuineAt + 1 + random.nextInt(arrivals.size() - genuineAt), forgedCopyOf(insert));
				}
			}

			var doc = new RgaDocument();
			List<Operation> held = new ArrayList<>(); // in arrival order
			for (Operation arriving : arrivals) {
				held.add(arriving);
				boolean progress = true;
				while (progress) {
					progress = false;
					for (Iterator<Operation> it = held.iterator(); it.hasNext(); ) {
						Operation op = it.next();
						var before = snapshot(doc);
						ApplyResult checked = doc.check(op);
						assertThat(snapshot(doc)).as("seed %d: check(%s) changed the replica", seed, op).isEqualTo(before);
						ApplyResult applied = doc.apply(op);
						assertThat(applied).as("seed %d: check vs apply for %s", seed, op).isEqualTo(checked);
						seen.merge(applied.getClass(), 1, Integer::sum);

						if (applied instanceof MissingDependency) {
							continue; // stays held and is retried (D-022)
						}
						it.remove();
						if (applied instanceof Applied || applied instanceof AlreadyDeleted) {
							// Something changed, so an older held op may now be ready. Restart from the
							// oldest: finishing this pass could let a later arrival apply before an
							// earlier one (found on seed 15: a forged copy beat the genuine op this way).
							progress = true;
							break;
						}
					}
				}
			}
			assertThat(held).as("seed %d: every dependency arrived", seed).isEmpty();
			// The forged copies were rejected, so the result equals the live replicas.
			assertThat(doc.elements()).as("seed %d", seed).isEqualTo(net.replicas.getFirst().elements());
		}
		assertThat(seen.keySet()).as("every outcome occurred").containsExactlyInAnyOrder(
			Applied.class, Duplicate.class, AlreadyDeleted.class, MissingDependency.class, Invalid.class);
		System.out.printf("RgaCheckTests: outcomes over 300 seeds: %s%n", seen);
	}

	// --- helpers --------------------------------------------------------------------------------

	/** Same ID and parent, another character: something only a buggy or malicious replica sends. */
	private static Insert forgedCopyOf(Insert insert) {
		int other = insert.codePoint() == 'Q' ? 'R' : 'Q';
		return new Insert(insert.id(), insert.after(), other);
	}

	/** Invalid carries a free-text reason; compare only its type. Everything else, by value. */
	private static void assertSameOutcome(ApplyResult actual, ApplyResult expected) {
		if (expected instanceof Invalid) {
			assertThat(actual).isInstanceOf(Invalid.class);
		} else {
			assertThat(actual).isEqualTo(expected);
		}
	}
}
