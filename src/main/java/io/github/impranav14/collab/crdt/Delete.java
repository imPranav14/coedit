package io.github.impranav14.collab.crdt;

import java.util.Objects;

/**
 * "Mark element {@code target} as deleted."
 *
 * <p>The element is not removed; it becomes a tombstone (I4). It stays in the structure because a
 * concurrent insert may still reference it as its {@code after}.
 *
 * <p>A delete has its own {@code id}, separate from its target's, so that it can be deduplicated
 * and logged like any other operation, and so that generating it advances the Lamport clock. Its
 * Lamport value must exceed the target's for the same reason as {@link Insert}: a replica can only
 * delete an element it has already received.
 *
 * @param id     this operation's identity; never {@link OpId#HEAD}
 * @param target the element to delete; never {@link OpId#HEAD}
 */
public record Delete(OpId id, OpId target) implements Operation {

	public Delete {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(target, "target");
		if (id.isHead()) {
			throw new IllegalArgumentException("a delete's id cannot be HEAD");
		}
		if (target.isHead()) {
			throw new IllegalArgumentException("HEAD cannot be deleted");
		}
		if (id.lamport() <= target.lamport()) {
			throw new IllegalArgumentException("delete " + id + " must have a larger Lamport value than " + target);
		}
	}
}
