package io.github.impranav14.collab.crdt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Plain JUnit: no Spring context, no Docker. */
class OpIdTests {

	@Test
	void lamportDecidesBeforeReplicaId() {
		assertThat(new OpId(1, "zzz")).isLessThan(new OpId(2, "aaa"));
	}

	@Test
	void replicaIdBreaksLamportTies() {
		// The worked example: (3,bob) sorts above (3,alice), so bob's concurrent insert goes first.
		assertThat(new OpId(3, "bob")).isGreaterThan(new OpId(3, "alice"));
	}

	@Test
	void replicaIdsCompareByUtf16CodeUnitsLikeJavaScript() {
		// 'B' (66) < 'a' (97): uppercase sorts before lowercase. JS "Bob" < "alice" is also true.
		assertThat(new OpId(1, "Bob")).isLessThan(new OpId(1, "alice"));
		// A prefix sorts first, as in JS.
		assertThat(new OpId(1, "bo")).isLessThan(new OpId(1, "bob"));
	}

	@Test
	void extremeLamportValuesCompareCorrectly() {
		// Guards against the (int) (a - b) comparator bug, which gets large gaps wrong.
		assertThat(new OpId(1, "a")).isLessThan(new OpId(OpId.MAX_LAMPORT, "a"));
		assertThat(new OpId(OpId.MAX_LAMPORT, "a")).isGreaterThan(new OpId(1, "a"));
	}

	@Test
	void headIsSmallerThanEveryRealId() {
		assertThat(OpId.HEAD).isLessThan(new OpId(1, "-"));
		assertThat(OpId.HEAD.isHead()).isTrue();
		assertThat(new OpId(1, "a").isHead()).isFalse();
		assertThat(new OpId(0, "")).isEqualTo(OpId.HEAD);
	}

	@Test
	void orderIsConsistentWithEquals() {
		var a = new OpId(5, "alice");
		var same = new OpId(5, "alice");
		assertThat(a.compareTo(same)).isZero();
		assertThat(a).isEqualTo(same).hasSameHashCodeAs(same);
	}

	@Test
	void worksAsAHashMapKey() {
		Map<OpId, String> index = new HashMap<>();
		index.put(new OpId(3, "alice"), "x");
		assertThat(index.get(new OpId(3, "alice"))).isEqualTo("x");
		assertThat(index.get(new OpId(3, "bob"))).isNull();
	}

	@Test
	void sortingUsesTheTotalOrder() {
		var ids = new ArrayList<>(List.of(new OpId(3, "bob"), new OpId(2, "alice"), new OpId(3, "alice"), OpId.HEAD));
		ids.sort(OpId.ORDER);
		assertThat(ids).containsExactly(OpId.HEAD, new OpId(2, "alice"), new OpId(3, "alice"), new OpId(3, "bob"));
	}

	@Test
	void maxLamportIsJavaScriptsMaxSafeInteger() {
		assertThat(OpId.MAX_LAMPORT).isEqualTo(9_007_199_254_740_991L);
		new OpId(OpId.MAX_LAMPORT, "a"); // allowed
		assertThatThrownBy(() -> new OpId(OpId.MAX_LAMPORT + 1, "a")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new OpId(Long.MAX_VALUE, "a")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void negativeLamportIsRejected() {
		assertThatThrownBy(() -> new OpId(-1, "a")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void lamportZeroIsReservedForHead() {
		assertThatThrownBy(() -> new OpId(0, "alice"))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("reserved for HEAD");
	}

	@Test
	void nullReplicaIdIsRejected() {
		assertThatThrownBy(() -> new OpId(1, null)).isInstanceOf(NullPointerException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "al ice", "alice!", "émile", "a/b",
		"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}) // 65 characters
	void invalidReplicaIdsAreRejected(String replicaId) {
		assertThatThrownBy(() -> new OpId(1, replicaId)).isInstanceOf(IllegalArgumentException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {"a", "Alice_2", "tab-7f3e", "0", "-", "_",
		"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}) // 64 characters
	void validReplicaIdsAreAccepted(String replicaId) {
		assertThat(new OpId(1, replicaId).replicaId()).isEqualTo(replicaId);
	}

	@Test
	void toStringIsReadableInTestFailures() {
		assertThat(new OpId(3, "alice")).hasToString("(3,alice)");
		assertThat(OpId.HEAD).hasToString("HEAD");
	}
}
