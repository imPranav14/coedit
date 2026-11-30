package io.github.impranav14.collab.crdt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks that need only the operation itself. Checks that need a replica come in increment 2. */
class OperationTests {

	private static final OpId A = new OpId(1, "alice");

	@Test
	void insertAtTheStartReferencesHead() {
		var insert = new Insert(new OpId(1, "alice"), OpId.HEAD, 'A');
		assertThat(insert.after().isHead()).isTrue();
	}

	@Test
	void insertMayUseAnyLargerLamportThanItsParent() {
		// Bob's clock can be far ahead of the element he inserts after.
		new Insert(new OpId(2, "bob"), A, 'y');
		new Insert(new OpId(500, "bob"), A, 'y');
	}

	@Test
	void insertWithEqualLamportToItsParentBreaksI2() {
		// (1,bob) after (1,alice): Bob's clock did not advance when he received A.
		assertThatThrownBy(() -> new Insert(new OpId(1, "bob"), A, 'y'))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("larger Lamport value");
	}

	@Test
	void insertWithSmallerLamportThanItsParentBreaksI2() {
		assertThatThrownBy(() -> new Insert(new OpId(4, "bob"), new OpId(9, "alice"), 'y'))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void insertCannotUseHeadAsItsOwnId() {
		assertThatThrownBy(() -> new Insert(OpId.HEAD, OpId.HEAD, 'x'))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("cannot be HEAD");
	}

	@Test
	void insertAcceptsCodePointsOutsideTheBmp() {
		// 😀 is U+1F600: one code point, two UTF-16 units. One element (D-023).
		int grinning = "😀".codePointAt(0);
		assertThat(grinning).isEqualTo(0x1F600);
		assertThat(new Insert(new OpId(1, "a"), OpId.HEAD, grinning).codePoint()).isEqualTo(0x1F600);
	}

	@Test
	void insertAcceptsNewlineAndTab() {
		// Document text, unlike a title, legitimately contains line breaks.
		new Insert(new OpId(1, "a"), OpId.HEAD, '\n');
		new Insert(new OpId(1, "a"), OpId.HEAD, '\t');
	}

	@ParameterizedTest
	@ValueSource(ints = {0xD800, 0xDBFF, 0xDC00, 0xDFFF, -1, 0x110000})
	void insertRejectsSurrogatesAndOutOfRangeValues(int codePoint) {
		// A lone surrogate is half of a character such as 😀; it is not text on its own.
		assertThatThrownBy(() -> new Insert(new OpId(1, "a"), OpId.HEAD, codePoint))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("Unicode scalar value");
	}

	@Test
	void insertRejectsNulls() {
		assertThatThrownBy(() -> new Insert(null, OpId.HEAD, 'x')).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new Insert(A, null, 'x')).isInstanceOf(NullPointerException.class);
	}

	@Test
	void deleteTargetsAnExistingElementId() {
		var delete = new Delete(new OpId(4, "alice"), new OpId(2, "alice"));
		assertThat(delete.target()).isEqualTo(new OpId(2, "alice"));
	}

	@Test
	void deleteCannotTargetHead() {
		assertThatThrownBy(() -> new Delete(new OpId(4, "alice"), OpId.HEAD))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("HEAD cannot be deleted");
	}

	@Test
	void deleteCannotUseHeadAsItsOwnId() {
		assertThatThrownBy(() -> new Delete(OpId.HEAD, A)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void deleteMustComeAfterItsTarget() {
		assertThatThrownBy(() -> new Delete(new OpId(1, "bob"), A))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("larger Lamport value");
	}

	@Test
	void deleteRejectsNulls() {
		assertThatThrownBy(() -> new Delete(null, A)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new Delete(new OpId(2, "a"), null)).isInstanceOf(NullPointerException.class);
	}

	@Test
	void switchOverOperationIsExhaustive() {
		// No default branch: if a third Operation type is ever added, this stops compiling.
		Operation op = new Delete(new OpId(2, "a"), A);
		String kind = switch (op) {
			case Insert _ -> "insert"; // "_": an unnamed pattern variable (Java 22+), since it is unused
			case Delete _ -> "delete";
		};
		assertThat(kind).isEqualTo("delete");
	}

	@Test
	void applyResultsAreValues() {
		assertThat(new ApplyResult.Applied()).isEqualTo(new ApplyResult.Applied());
		assertThat(new ApplyResult.MissingDependency(A)).isEqualTo(new ApplyResult.MissingDependency(A));
		assertThat(new ApplyResult.MissingDependency(A)).isNotEqualTo(new ApplyResult.MissingDependency(new OpId(2, "a")));
		assertThatThrownBy(() -> new ApplyResult.Invalid(null)).isInstanceOf(NullPointerException.class);
	}
}
