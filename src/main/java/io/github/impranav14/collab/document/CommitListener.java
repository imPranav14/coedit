package io.github.impranav14.collab.document;

import java.util.UUID;

import io.github.impranav14.collab.crdt.Operation;

/**
 * Told about every op that {@link DocumentEditor} newly commits (D-043). The real-time layer
 * implements it to broadcast each op to the document's subscribers; this package does not know who
 * listens, so the dependency points from transport to domain, never back.
 *
 * <p>The contract, which {@link DocumentEditor} guarantees:
 * <ul>
 * <li><b>After COMMIT and after the in-memory apply:</b> the op is durable and visible in
 * {@link DocumentEditor#content}. A listener never announces something that could still vanish.</li>
 * <li><b>Once per committed op, never for a duplicate or a rejection.</b></li>
 * <li><b>Under the document's lock, so in seq order</b> for a document. A listener therefore must
 * be quick and must not block: it holds up every other submit to that document.</li>
 * <li><b>A listener's exception is logged, not thrown.</b> The op is already committed; failing the
 * submit would make the client resend something that succeeded. A missed announcement is recovered
 * by catch-up from the log (D-042).</li>
 * </ul>
 */
@FunctionalInterface
public interface CommitListener {

	void committed(UUID documentId, long seq, Operation op);
}
