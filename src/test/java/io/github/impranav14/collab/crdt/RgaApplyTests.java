package io.github.impranav14.collab.crdt;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.crdt.ApplyResult.AlreadyDeleted;
import io.github.impranav14.collab.crdt.ApplyResult.Applied;
import io.github.impranav14.collab.crdt.ApplyResult.Duplicate;
import io.github.impranav14.collab.crdt.ApplyResult.Invalid;
import io.github.impranav14.collab.crdt.ApplyResult.MissingDependency;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Applying operations that came from other replicas. Plain JUnit, no Spring.
 *
 * <p>The worked example from the Phase 3 plan: Alice typed "AB"; then, concurrently, Alice inserts
 * 'x' and Bob inserts 'y' between A and B. Expected everywhere: "AyxB", because (3,bob) > (3,alice).
 */
class RgaApplyTests {

	static final Insert A = ins(1, "alice", OpId.HEAD, 'A');
	static final Insert B = ins(2, "alice", A.id(), 'B');
	static final Insert X = ins(3, "alice", A.id(), 'x');
	static final Insert Y = ins(3, "bob", A.id(), 'y');

	// --- the integration rule -------------------------------------------------------------

	@Test
	void emptyDocument() {
		var doc = new RgaDocument();
		assertThat(doc.text()).isEmpty();
		assertThat(doc.visibleLength()).isZero();
		assertThat(doc.clock()).isZero();
		assertThat(doc.elements()).isEmpty();
	}

	@Test
	void insertsBuildText() {
		var doc = applied(A, B);
		assertThat(doc.text()).isEqualTo("AB");
		assertThat(doc.visibleLength()).isEqualTo(2);
	}

	@Test
	void concurrentInsertsAtOnePositionConvergeInBothArrivalOrders() {
		var alice = applied(A, B, X, Y); // Alice: her own x first, then Bob's y
		var bob = applied(A, B, Y, X);   // Bob: his own y first, then Alice's x

		assertThat(alice.text()).isEqualTo("AyxB");
		assertThat(bob.text()).isEqualTo("AyxB");
		// Same structure, not just same text.
		assertThat(alice.elements()).isEqualTo(bob.elements());
		// Both characters survived: neither user's edit was lost.
		assertThat(alice.visibleLength()).isEqualTo(4);
	}

	@Test
	void concurrentRunsOfTypingDoNotInterleave() {
		// Alice types "Hi" and Bob types "yo", both starting right after A. Each character's parent
		// is the previous character, so each run is one subtree, placed as a whole.
		var h = ins(3, "alice", A.id(), 'H');
		var i = ins(4, "alice", h.id(), 'i');
		var y = ins(3, "bob", A.id(), 'y');
		var o = ins(4, "bob", y.id(), 'o');

		var aliceFirst = applied(A, B, h, i, y, o);
		var bobFirst = applied(A, B, y, o, h, i);
		var mixed = applied(A, B, h, y, i, o);

		// (3,bob) > (3,alice), so Bob's whole run comes first; B (2,alice) is A's smallest child.
		assertThat(aliceFirst.text()).isEqualTo("AyoHiB");
		assertThat(bobFirst.elements()).isEqualTo(aliceFirst.elements());
		assertThat(mixed.elements()).isEqualTo(aliceFirst.elements());
	}

	@Test
	void theSkipPassesALargerSiblingsWholeSubtree() {
		// P has a child s (5,a), which has a child d (6,a). n (4,b) is P's other, smaller child.
		// n must land after d, not between s and d.
		var p = ins(1, "a", OpId.HEAD, 'P');
		var s = ins(5, "a", p.id(), 's');
		var d = ins(6, "a", s.id(), 'd');
		var n = ins(4, "b", p.id(), 'n');

		var nLast = applied(p, s, d, n);
		var nFirst = applied(p, n, s, d);
		var nMiddle = applied(p, s, n, d);

		assertThat(nLast.text()).isEqualTo("Psdn");
		assertThat(nFirst.elements()).isEqualTo(nLast.elements());
		assertThat(nMiddle.elements()).isEqualTo(nLast.elements());
	}

	@Test
	void concurrentInsertsAtTheStartOfTheDocument() {
		// Z (5,bob) and A (1,alice) both go after HEAD: the larger ID comes first.
		var z = ins(5, "bob", OpId.HEAD, 'Z');
		assertThat(applied(A, B, z).text()).isEqualTo("ZAB");
		assertThat(applied(z, A, B).text()).isEqualTo("ZAB");
	}

	@Test
	void anEmojiIsOneElement() {
		var grin = ins(1, "a", OpId.HEAD, "😀".codePointAt(0));
		var doc = applied(grin);
		assertThat(doc.text()).isEqualTo("😀");
		assertThat(doc.visibleLength()).isEqualTo(1);   // one code point...
		assertThat(doc.text().length()).isEqualTo(2);   // ...two UTF-16 units
	}

	// --- deletes and tombstones -----------------------------------------------------------

	@Test
	void deleteHidesTheElementButKeepsItAsATombstone() {
		var doc = applied(A, B);
		assertThat(doc.apply(del(3, "alice", B.id()))).isEqualTo(new Applied());

		assertThat(doc.text()).isEqualTo("A");
		assertThat(doc.visibleLength()).isEqualTo(1);
		assertThat(doc.elements()).extracting(RgaDocument.Element::id).containsExactly(A.id(), B.id());
		assertThat(doc.elements().get(1).deleted()).isTrue();
	}

	@Test
	void anInsertAfterADeletedElementStillHasAnAnchor() {
		// After "AyxB": Alice deletes B while Bob concurrently types z after B.
		var deleteB = del(4, "alice", B.id());
		var z = ins(4, "bob", B.id(), 'z');

		var alice = applied(A, B, X, Y, deleteB, z);
		var bob = applied(A, B, Y, X, z, deleteB);

		assertThat(alice.text()).isEqualTo("Ayxz");
		assertThat(bob.elements()).isEqualTo(alice.elements());
	}

	@Test
	void deletingTheSameElementTwiceIsHarmless() {
		var doc = applied(A, B);
		var deleteB = del(3, "alice", B.id());
		assertThat(doc.apply(deleteB)).isEqualTo(new Applied());

		var before = snapshot(doc);
		assertThat(doc.apply(deleteB)).isEqualTo(new AlreadyDeleted()); // re-delivery
		assertThat(snapshot(doc)).isEqualTo(before);
		assertThat(doc.visibleLength()).isEqualTo(1); // not decremented twice
	}

	@Test
	void concurrentDeletesOfOneElementConverge() {
		var aliceDeletes = del(3, "alice", B.id());
		var bobDeletes = del(3, "bob", B.id());

		var one = new RgaDocument();
		applyAll(one, A, B, aliceDeletes);
		assertThat(one.apply(bobDeletes)).isEqualTo(new AlreadyDeleted());

		var two = new RgaDocument();
		applyAll(two, A, B, bobDeletes);
		assertThat(two.apply(aliceDeletes)).isEqualTo(new AlreadyDeleted());

		assertThat(one.elements()).isEqualTo(two.elements());
		assertThat(one.text()).isEqualTo("A");
	}

	// --- duplicates and invalid reuse -----------------------------------------------------

	@Test
	void reDeliveredInsertIsADuplicateAndChangesNothing() {
		var doc = applied(A, B, X);
		var before = snapshot(doc);

		assertThat(doc.apply(X)).isEqualTo(new Duplicate());
		assertThat(snapshot(doc)).isEqualTo(before);
	}

	@Test
	void sameIdWithDifferentCharacterIsInvalid() {
		var doc = applied(A, B, X);
		var before = snapshot(doc);

		var forged = ins(3, "alice", A.id(), 'Q'); // X's id, different character
		assertThat(doc.apply(forged)).isInstanceOf(Invalid.class);
		assertThat(snapshot(doc)).isEqualTo(before);
	}

	@Test
	void sameIdWithDifferentParentIsInvalid() {
		var doc = applied(A, B, X);
		var before = snapshot(doc);

		var forged = ins(3, "alice", B.id(), 'x'); // X's id and character, different position
		assertThat(doc.apply(forged)).isInstanceOf(Invalid.class);
		assertThat(snapshot(doc)).isEqualTo(before);
	}

	// --- missing dependencies (D-022) -----------------------------------------------------

	@Test
	void insertBeforeItsParentArrivedIsRejectedThenSucceedsOnRetry() {
		// Carol receives Bob's y before Alice's A.
		var carol = new RgaDocument();
		assertThat(carol.apply(Y)).isEqualTo(new MissingDependency(A.id()));
		assertThat(snapshot(carol)).isEqualTo(snapshot(new RgaDocument())); // still empty, clock 0

		applyAll(carol, A, B);
		assertThat(carol.apply(Y)).isEqualTo(new Applied());
		assertThat(carol.text()).isEqualTo("AyB");
	}

	@Test
	void deleteBeforeItsTargetArrivedIsRejected() {
		var doc = applied(A);
		var before = snapshot(doc);

		assertThat(doc.apply(del(9, "bob", B.id()))).isEqualTo(new MissingDependency(B.id()));
		assertThat(snapshot(doc)).isEqualTo(before); // clock not advanced to 9 either
	}

	// --- the Lamport clock ----------------------------------------------------------------

	@Test
	void clockTracksTheLargestAcceptedLamportValue() {
		var doc = applied(A, B);
		assertThat(doc.clock()).isEqualTo(2);

		doc.apply(ins(100, "bob", B.id(), 'z'));
		assertThat(doc.clock()).isEqualTo(100);

		doc.apply(ins(3, "alice", A.id(), 'x')); // a smaller value never moves it back
		assertThat(doc.clock()).isEqualTo(100);
	}

	@Test
	void deletesAdvanceTheClockToo() {
		var doc = applied(A, B);
		doc.apply(del(50, "bob", B.id()));
		assertThat(doc.clock()).isEqualTo(50);
	}

	// --- helpers --------------------------------------------------------------------------

	static Insert ins(long lamport, String replica, OpId after, int codePoint) {
		return new Insert(new OpId(lamport, replica), after, codePoint);
	}

	static Delete del(long lamport, String replica, OpId target) {
		return new Delete(new OpId(lamport, replica), target);
	}

	/** A fresh replica with every op applied; fails the test if any op was not Applied. */
	static RgaDocument applied(Operation... ops) {
		var doc = new RgaDocument();
		applyAll(doc, ops);
		return doc;
	}

	static void applyAll(RgaDocument doc, Operation... ops) {
		for (Operation op : ops) {
			assertThat(doc.apply(op)).as("applying %s", op).isEqualTo(new Applied());
		}
	}

	/** Everything observable about a replica, for "this changed nothing" assertions (I6). */
	record Snapshot(List<RgaDocument.Element> elements, String text, int visibleLength, long clock) {
	}

	static Snapshot snapshot(RgaDocument doc) {
		return new Snapshot(doc.elements(), doc.text(), doc.visibleLength(), doc.clock());
	}

	static Snapshot snapshotOf(LocalReplica replica) {
		return new Snapshot(replica.elements(), replica.text(), replica.visibleLength(), replica.clock());
	}
}
