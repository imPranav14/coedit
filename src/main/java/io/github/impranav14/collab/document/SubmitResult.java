package io.github.impranav14.collab.document;

import java.util.Objects;

import io.github.impranav14.collab.crdt.ApplyResult;

/**
 * What happened to one submitted op. Phase 5 turns this into the reply to the client.
 */
public sealed interface SubmitResult {

	/** Newly committed at {@code seq}: durable, and applied to the in-memory replica. */
	record Committed(long seq) implements SubmitResult {
	}

	/**
	 * This exact op was committed earlier, at {@code seq}; nothing was written now. A client that
	 * resends after a lost reply gets the same seq back, so retrying is safe (effectively once).
	 */
	record Duplicate(long seq) implements SubmitResult {
	}

	/**
	 * Refused; nothing was written and no seq was used. {@code reason} is a
	 * {@link ApplyResult.MissingDependency} (the op refers to an element this document doesn't have)
	 * or an {@link ApplyResult.Invalid} (for example, its ID is already used by a different op).
	 */
	record Rejected(ApplyResult reason) implements SubmitResult {
		// "public": records nested in an interface are implicitly public, and a canonical
		// constructor may not be less visible than its record.
		public Rejected {
			Objects.requireNonNull(reason, "reason");
			if (!(reason instanceof ApplyResult.MissingDependency || reason instanceof ApplyResult.Invalid)) {
				throw new IllegalArgumentException("not a rejection: " + reason);
			}
		}
	}
}
