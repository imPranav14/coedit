package io.github.impranav14.collab.crdt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.impranav14.collab.crdt.ApplyResult.Applied;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Local edits: turning "typed at position i" into ID-based operations. Plain JUnit. */
class LocalReplicaTests {

	@Test
	void typingBuildsAChainOfInserts() {
		var alice = new LocalReplica("alice");
		List<Insert> ops = alice.insertText(0, "Hey");

		assertThat(alice.text()).isEqualTo("Hey");
		assertThat(alice.clock()).isEqualTo(3);
		// Each character is inserted after the previous one: one chain, IDs 1, 2, 3.
		assertThat(ops).containsExactly(
			new Insert(new OpId(1, "alice"), OpId.HEAD, 'H'),
			new Insert(new OpId(2, "alice"), new OpId(1, "alice"), 'e'),
			new Insert(new OpId(3, "alice"), new OpId(2, "alice"), 'y'));
	}

	@Test
	void insertAtStartMiddleAndEnd() {
		var r = new LocalReplica("r");
		r.insertText(0, "bd");
		r.insert(0, 'a');
		r.insert(2, 'c');
		r.insert(4, 'e');
		assertThat(r.text()).isEqualTo("abcde");
	}

	@Test
	void deleteAtStartMiddleAndEnd() {
		var r = new LocalReplica("r");
		r.insertText(0, "abcde");
		r.delete(4);
		r.delete(2);
		r.delete(0);
		assertThat(r.text()).isEqualTo("bd");
		assertThat(r.visibleLength()).isEqualTo(2);
	}

	@Test
	void deleteTargetsTheVisibleElementAndSkipsTombstones() {
		var r = new LocalReplica("r");
		r.insertText(0, "abc");
		r.delete(1); // b
		Delete op = r.delete(1); // now c, the 2nd visible element, not the tombstone b
		assertThat(op.target()).isEqualTo(new OpId(3, "r"));
		assertThat(r.text()).isEqualTo("a");
	}

	@Test
	void insertNextToATombstoneLandsAtTheRequestedVisiblePosition() {
		var r = new LocalReplica("r");
		r.insertText(0, "abc");
		r.delete(1); // "ac", list a b† c
		Insert x = r.insert(1, 'X');

		assertThat(r.text()).isEqualTo("aXc");
		assertThat(x.after()).isEqualTo(new OpId(1, "r")); // after a, the visible element at 0
		// X sits before the tombstone, directly after its parent.
		assertThat(r.elements()).extracting(e -> Character.toString(e.codePoint()))
			.containsExactly("a", "X", "b", "c");
	}

	@Test
	void anotherReplicaApplyingTheReturnedOpsEndsUpIdentical() {
		var alice = new LocalReplica("alice");
		var bob = new LocalReplica("bob");
		List<Operation> sent = new ArrayList<>(alice.insertText(0, "hello"));
		sent.add(alice.delete(0));
		sent.add(alice.insert(0, 'J'));

		for (Operation op : sent) {
			assertThat(bob.apply(op)).isEqualTo(new Applied());
		}
		assertThat(bob.text()).isEqualTo("Jello");
		assertThat(bob.elements()).isEqualTo(alice.elements());
	}

	@Test
	void theNextLocalOpIsNumberedAboveEverythingReceived() {
		// The clock example from the plan: Bob receives Alice's ops, so his next ID is above them.
		var alice = new LocalReplica("alice");
		var bob = new LocalReplica("bob");
		for (Insert op : alice.insertText(0, "AB")) {
			bob.apply(op);
		}
		Insert y = bob.insert(1, 'y');
		assertThat(y.id()).isEqualTo(new OpId(3, "bob"));
		assertThat(alice.apply(y)).isEqualTo(new Applied()); // Alice accepts it: I2 holds
	}

	@Test
	void concurrentTypingAtTheSameSpotMergesWithoutInterleaving() {
		var alice = new LocalReplica("alice");
		var bob = new LocalReplica("bob");
		for (Insert op : alice.insertText(0, "[]")) {
			bob.apply(op);
		}
		// Both type between the brackets before seeing each other's text.
		List<Insert> fromAlice = alice.insertText(1, "cat");
		List<Insert> fromBob = bob.insertText(1, "dog");
		fromBob.forEach(alice::apply);
		fromAlice.forEach(bob::apply);

		assertThat(alice.text()).isEqualTo(bob.text()).isIn("[catdog]", "[dogcat]");
		assertThat(alice.text()).isEqualTo("[dogcat]"); // (3,bob) > (3,alice)
		assertThat(alice.elements()).isEqualTo(bob.elements());
	}

	@Test
	void emojiIsTypedAndDeletedAsOneCharacter() {
		var r = new LocalReplica("r");
		List<Insert> ops = r.insertText(0, "a😀b");
		assertThat(ops).hasSize(3);
		assertThat(r.visibleLength()).isEqualTo(3);

		r.delete(1);
		assertThat(r.text()).isEqualTo("ab"); // never half an emoji
	}

	@Test
	void textWithALoneSurrogateIsRejectedWithoutInsertingAnything() {
		var r = new LocalReplica("r");
		r.insertText(0, "x");
		var before = RgaApplyTests.snapshotOf(r);

		assertThatThrownBy(() -> r.insertText(1, "ab\uD800"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("lone surrogate");
		assertThat(RgaApplyTests.snapshotOf(r)).isEqualTo(before); // not "xab"
	}

	@Test
	void invalidCodePointIsRejectedWithoutChangingTheReplica() {
		var r = new LocalReplica("r");
		r.insertText(0, "x");
		var before = RgaApplyTests.snapshotOf(r);

		assertThatThrownBy(() -> r.insert(1, 0xD800)).isInstanceOf(IllegalArgumentException.class);
		assertThat(RgaApplyTests.snapshotOf(r)).isEqualTo(before); // clock not consumed either
	}

	@Test
	void indexesOutsideTheTextAreRejected() {
		var r = new LocalReplica("r");
		assertThatThrownBy(() -> r.delete(0)).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> r.insert(1, 'x')).isInstanceOf(IndexOutOfBoundsException.class);
		r.insertText(0, "ab");
		assertThatThrownBy(() -> r.insert(-1, 'x')).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> r.insert(3, 'x')).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> r.delete(2)).isInstanceOf(IndexOutOfBoundsException.class);
		assertThatThrownBy(() -> r.insertText(3, "x")).isInstanceOf(IndexOutOfBoundsException.class);
		assertThat(r.text()).isEqualTo("ab");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "has space", "ünïcode"})
	void invalidReplicaIdsAreRejected(String replicaId) {
		assertThatThrownBy(() -> new LocalReplica(replicaId)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void nullReplicaIdIsRejected() {
		assertThatThrownBy(() -> new LocalReplica(null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void anExhaustedClockStopsLocalEditsCleanly() {
		var r = new LocalReplica("alice");
		r.apply(new Insert(new OpId(OpId.MAX_LAMPORT, "bob"), OpId.HEAD, 'z'));
		var before = RgaApplyTests.snapshotOf(r);

		assertThatThrownBy(() -> r.insert(0, 'a')).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("exhausted");
		assertThatThrownBy(() -> r.delete(0)).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> r.insertText(0, "ab")).isInstanceOf(IllegalStateException.class);
		assertThat(RgaApplyTests.snapshotOf(r)).isEqualTo(before);
	}

	@Test
	void typingMoreCharactersThanLamportValuesLeftInsertsNone() {
		// One value left (MAX_LAMPORT), two characters: without the up-front check, 'a' would be
		// inserted and then 'b' would fail, leaving an op that was never returned to the caller.
		var r = new LocalReplica("alice");
		r.apply(new Insert(new OpId(OpId.MAX_LAMPORT - 1, "bob"), OpId.HEAD, 'z'));
		var before = RgaApplyTests.snapshotOf(r);

		assertThatThrownBy(() -> r.insertText(0, "ab")).isInstanceOf(IllegalStateException.class);
		assertThat(RgaApplyTests.snapshotOf(r)).isEqualTo(before);

		r.insertText(0, "a"); // exactly one value left: still allowed
		assertThat(r.text()).isEqualTo("az");
	}

	/**
	 * A single replica must behave exactly like a plain list of code points given the same edits.
	 * Random but reproducible: each seed always produces the same edits, and a failure names it.
	 * This checks local index handling, including tombstones, which pile up as the run goes on.
	 */
	@Test
	void randomLocalEditsMatchAPlainListModel() {
		int[] alphabet = {'a', 'b', 'c', '\n', ' ', 0x1F600, 0xE9};
		for (long seed = 0; seed < 200; seed++) {
			var random = new Random(seed);
			var replica = new LocalReplica("r");
			List<Integer> model = new ArrayList<>();

			for (int step = 0; step < 300; step++) {
				boolean doInsert = model.isEmpty() || random.nextInt(3) > 0; // about 2 inserts : 1 delete
				if (doInsert) {
					int index = random.nextInt(model.size() + 1);
					int codePoint = alphabet[random.nextInt(alphabet.length)];
					replica.insert(index, codePoint);
					model.add(index, codePoint);
				} else {
					int index = random.nextInt(model.size());
					replica.delete(index);
					model.remove(index);
				}
				String expected = model.stream().map(Character::toString).collect(Collectors.joining());
				assertThat(replica.text()).as("seed %d, step %d", seed, step).isEqualTo(expected);
				assertThat(replica.visibleLength()).as("seed %d, step %d", seed, step).isEqualTo(model.size());
			}
		}
	}
}
