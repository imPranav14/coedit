package io.github.impranav14.collab.realtime;

import io.github.impranav14.collab.crdt.OpId;

/**
 * An op's ID on the wire: {@code {"lamport": 3, "replica": "k3F9..."}}.
 *
 * <p>The start of the document (HEAD) is never written as an OpIdMessage: a field that refers to it
 * is JSON {@code null}. So there is exactly one way to say "the start", and {@code lamport: 0} is
 * rejected as malformed.
 *
 * <p>Lamport values are at most 2^53 - 1 (D-026), so a JavaScript number holds them exactly.
 */
public record OpIdMessage(long lamport, String replica) {

	public static OpIdMessage from(OpId id) {
		if (id.isHead()) {
			throw new IllegalArgumentException("HEAD is written as null, not as an op ID");
		}
		return new OpIdMessage(id.lamport(), id.replicaId());
	}

	/** For fields where HEAD is allowed: null means HEAD. */
	static OpIdMessage fromReference(OpId reference) {
		return reference.isHead() ? null : from(reference);
	}

	/**
	 * @throws IllegalArgumentException if the replica is missing or either part is out of range;
	 *         the {@link OpId} constructor applies the same rules as everywhere else
	 */
	public OpId toOpId() {
		if (replica == null) {
			throw new IllegalArgumentException("op ID has no replica");
		}
		if (lamport == 0) {
			throw new IllegalArgumentException("lamport must be at least 1 (the start of the document is written as null)");
		}
		return new OpId(lamport, replica);
	}
}
