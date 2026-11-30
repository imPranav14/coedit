package io.github.impranav14.collab.crdt;

import java.util.Objects;

/**
 * What happened when a replica applied an {@link Operation}. A value, not an exception, because
 * every case except {@link Applied} is a normal event in a distributed system (D-026): ops arrive
 * twice after a reconnect, and arrive before what they depend on.
 *
 * <p>Accepted, the replica now reflects the op: {@link Applied}, {@link Duplicate},
 * {@link AlreadyDeleted}. Rejected, the replica is unchanged (invariant I6):
 * {@link MissingDependency}, {@link Invalid}.
 */
public sealed interface ApplyResult {

	/** The op changed the replica. */
	record Applied() implements ApplyResult {
	}

	/** This exact insert was applied before; nothing changed. */
	record Duplicate() implements ApplyResult {
	}

	/** The target was already a tombstone (a re-delivered or concurrent delete); nothing changed. */
	record AlreadyDeleted() implements ApplyResult {
	}

	/**
	 * The op references an element this replica has not received yet (D-022). Nothing changed.
	 * The caller should deliver {@code missing} first, then retry.
	 */
	record MissingDependency(OpId missing) implements ApplyResult {
		public MissingDependency {
			Objects.requireNonNull(missing, "missing");
		}
	}

	/**
	 * The op can never be applied: its id is already used by an element with different content.
	 * That means a buggy or malicious replica. Nothing changed.
	 */
	record Invalid(String reason) implements ApplyResult {
		public Invalid {
			Objects.requireNonNull(reason, "reason");
		}
	}
}
