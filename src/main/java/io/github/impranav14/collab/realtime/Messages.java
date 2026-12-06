package io.github.impranav14.collab.realtime;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The other messages of the STOMP contract (D-044, D-047). Each record is one JSON message;
 * {@code docs/MESSAGING.md} (increment 6) describes the contract as a whole.
 */
final class Messages {

	private Messages() {
	}

	/**
	 * Client → server, SEND {@code /app/docs/{documentId}/ops}: one or more ops, e.g. a typed run
	 * or a paste. Each op is submitted on its own, in order; one {@link Ack} answers the batch.
	 */
	record OpBatch(List<OpMessage> ops) {
	}

	/**
	 * Server → every subscriber of {@code /topic/docs/{documentId}}, once per committed op, in seq
	 * order (D-043). Sent only after COMMIT, so nobody sees an op that could still vanish.
	 */
	record Broadcast(long seq, OpMessage op) {
	}

	/**
	 * Response of {@code GET /api/documents/{id}/ops?afterSeq=N&limit=L}: committed ops in seq order,
	 * each in exactly the {@link Broadcast} shape, so a client feeds fetched and live ops through the
	 * same code; and the document's {@code lastSeq} when the page was read. More pages exist while the
	 * last entry's seq is below {@code lastSeq}.
	 */
	record OpsPage(UUID documentId, List<Broadcast> ops, long lastSeq) {
	}

	/** Server → the sender only, {@code /user/queue/acks}: what happened to each op of one batch. */
	record Ack(UUID documentId, List<OpResult> results) {
	}

	/**
	 * The fate of one op. {@code status} is one of:
	 * <ul>
	 * <li>{@code committed}: durably committed now, at {@code seq} (D-047);</li>
	 * <li>{@code duplicate}: this exact op was committed earlier, at {@code seq}; also durable;</li>
	 * <li>{@code rejected}: refused, nothing written; {@code reason} says why (see {@link Reason});</li>
	 * <li>{@code error}: the server failed before deciding (e.g. the database was unreachable);
	 *     nothing was committed for this op, so the client may resend it.</li>
	 * </ul>
	 * Absent fields are left out of the JSON.
	 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record OpResult(OpIdMessage opId, String status, Long seq, String reason, String detail) {

		static OpResult committed(OpIdMessage opId, long seq) {
			return new OpResult(opId, "committed", seq, null, null);
		}

		static OpResult duplicate(OpIdMessage opId, long seq) {
			return new OpResult(opId, "duplicate", seq, null, null);
		}

		static OpResult rejected(OpIdMessage opId, String reason, String detail) {
			return new OpResult(opId, "rejected", null, reason, detail);
		}

		static OpResult error(OpIdMessage opId, String detail) {
			return new OpResult(opId, "error", null, null, detail);
		}
	}

	/** The {@code reason} values of a rejected op. */
	static final class Reason {
		/** The message does not describe a valid op (missing field, value out of range, ...). */
		static final String MALFORMED = "malformed";
		/** The op's ID carries another replica ID than this session's (D-041). */
		static final String REPLICA_MISMATCH = "replica-mismatch";
		/** The op refers to an element the document does not have; {@code detail} names it. */
		static final String MISSING_DEPENDENCY = "missing-dependency";
		/** The op's ID is already used by a different op, or the op is otherwise invalid. */
		static final String INVALID = "invalid";
		/** The document does not exist. */
		static final String NO_SUCH_DOCUMENT = "no-such-document";
		/**
		 * A newer session has connected with this session's replica ID (a reconnect), so this one
		 * may no longer submit (Entry 067). Its client should use the newer connection.
		 */
		static final String SUPERSEDED_SESSION = "superseded-session";

		private Reason() {
		}
	}
}
