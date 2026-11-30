package io.github.impranav14.collab.crdt;

import java.util.Objects;

/**
 * "Create element {@code id}, holding {@code codePoint}, right after element {@code after}."
 *
 * <p>The position is a reference to another element, never a numeric index, because an index only
 * means something relative to the sender's view of the document at the moment it typed.
 *
 * <p>Invariant I2: {@code id.lamport() > after.lamport()}. An honest replica always satisfies it,
 * because it had to receive {@code after} before inserting after it, and receiving advanced its
 * clock past {@code after}'s Lamport value. RGA's integration rule is only correct when this holds
 * for every element, so an insert that breaks it is rejected here.
 *
 * @param id        the new element's identity; never {@link OpId#HEAD}
 * @param after     the element to insert after; {@link OpId#HEAD} means the start of the document
 * @param codePoint one Unicode code point (D-023); never a lone UTF-16 surrogate
 */
public record Insert(OpId id, OpId after, int codePoint) implements Operation {

	public Insert {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(after, "after");
		if (id.isHead()) {
			throw new IllegalArgumentException("an insert's id cannot be HEAD");
		}
		if (id.lamport() <= after.lamport()) {
			throw new IllegalArgumentException("insert " + id + " must have a larger Lamport value than " + after);
		}
		if (!isUnicodeScalarValue(codePoint)) {
			throw new IllegalArgumentException("not a Unicode scalar value: " + codePoint);
		}
	}

	/** A valid code point that is not a UTF-16 surrogate, i.e. something that can be one element. */
	static boolean isUnicodeScalarValue(int codePoint) {
		return Character.isValidCodePoint(codePoint)
			&& !(codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE);
	}
}
