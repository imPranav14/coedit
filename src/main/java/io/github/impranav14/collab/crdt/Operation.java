package io.github.impranav14.collab.crdt;

/**
 * One edit to a document: an {@link Insert} or a {@link Delete}. These are the only two kinds;
 * {@code sealed} lets the compiler check that every {@code switch} over an Operation handles both.
 *
 * <p>Everything that can be checked from the operation alone is checked when it is constructed, so
 * an invalid operation cannot exist. Checks that need a replica's state (is this a duplicate? does
 * the referenced element exist yet?) are done by the replica when it applies the operation.
 */
public sealed interface Operation permits Insert, Delete {

	/** Unique per operation; see {@link OpId}. */
	OpId id();
}
