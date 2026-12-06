package io.github.impranav14.collab.document;

import java.time.Instant;
import java.util.Objects;

import io.github.impranav14.collab.crdt.Operation;

/**
 * One row of a document's operation log: the op, the seq it was committed at, and when.
 *
 * @param seq         commit order within the document, 1, 2, 3, ... with no gaps (D-029)
 * @param op          the CRDT operation, rebuilt through its constructor, so it is re-validated
 * @param committedAt server time of the commit; for showing history, never for ordering
 */
public record StoredOp(long seq, Operation op, Instant committedAt) {

	public StoredOp {
		Objects.requireNonNull(op, "op");
		Objects.requireNonNull(committedAt, "committedAt");
	}
}
