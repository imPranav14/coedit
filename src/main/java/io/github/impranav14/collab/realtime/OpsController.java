package io.github.impranav14.collab.realtime;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.impranav14.collab.crdt.ApplyResult;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.document.CorruptLogException;
import io.github.impranav14.collab.document.DocumentEditor;
import io.github.impranav14.collab.document.DocumentNotFoundException;
import io.github.impranav14.collab.document.SubmitResult;
import io.github.impranav14.collab.realtime.Messages.Ack;
import io.github.impranav14.collab.realtime.Messages.OpBatch;
import io.github.impranav14.collab.realtime.Messages.OpResult;
import io.github.impranav14.collab.realtime.Messages.Reason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.convert.ConversionException;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.handler.annotation.support.MethodArgumentTypeMismatchException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;

/**
 * Receives ops over STOMP and answers the sender (D-044, D-047).
 *
 * <p>{@code SEND /app/docs/{documentId}/ops} with an {@link OpBatch}. Each op is submitted on its
 * own, in order; the sender alone gets one {@link Ack} on {@code /user/queue/acks} with a result per
 * op. Everyone subscribed to the document (the sender too) gets each committed op through
 * {@link BroadcastingCommitListener}, which the editor calls after COMMIT.
 *
 * <p>Replies use {@code @SendToUser(broadcast = false)}: the ack goes only to the session that sent
 * the batch, not to every session of the same replica ID (a reconnecting tab has two for a while).
 *
 * <p>Rejections are acks, never STOMP ERROR frames, so one bad op never costs the client its
 * connection. An unreadable message (bad JSON, unknown op type, bad document ID) fails before
 * {@link #ops} runs; {@link #unreadable} turns that into a {@code malformed} rejection. Without that
 * handler Spring would only log the exception and the client would wait for an ack forever.
 */
@Controller
class OpsController {

	private static final Logger log = LoggerFactory.getLogger(OpsController.class);
	private static final Pattern DOCUMENT_IN_DESTINATION = Pattern.compile("/docs/([^/]+)/ops$");

	private final DocumentEditor editor;
	private final ReplicaSessions replicaSessions;

	OpsController(DocumentEditor editor, ReplicaSessions replicaSessions) {
		this.editor = editor;
		this.replicaSessions = replicaSessions;
	}

	@MessageMapping("/docs/{documentId}/ops")
	@SendToUser(destinations = "/queue/acks", broadcast = false)
	Ack ops(@DestinationVariable UUID documentId, @Payload OpBatch batch, Principal principal,
		@Header(SimpMessageHeaderAccessor.SESSION_ID_HEADER) String sessionId) {
		List<OpMessage> messages = batch.ops() == null ? List.of() : batch.ops();
		List<OpResult> results = new ArrayList<>(messages.size());

		if (principal == null || !replicaSessions.isCurrent(principal.getName(), sessionId)) {
			// A newer connection with this replica ID exists (a reconnect): only it may submit.
			for (OpMessage message : messages) {
				results.add(OpResult.rejected(idOf(message), Reason.SUPERSEDED_SESSION,
					"a newer connection with this replica ID is active"));
			}
			return new Ack(documentId, results);
		}

		for (OpMessage message : messages) {
			results.add(submitOne(documentId, message, principal.getName()));
		}
		return new Ack(documentId, results);
	}

	private OpResult submitOne(UUID documentId, OpMessage message, String replicaId) {
		OpIdMessage id = idOf(message);
		Operation op;
		try {
			if (message == null) {
				throw new IllegalArgumentException("null op");
			}
			op = message.toOperation();
		} catch (IllegalArgumentException e) {
			return OpResult.rejected(id, Reason.MALFORMED, e.getMessage());
		}
		if (!op.id().replicaId().equals(replicaId)) {
			// A session may only send its own ops; otherwise two writers could mint the same ID (A-1).
			return OpResult.rejected(id, Reason.REPLICA_MISMATCH,
				"op belongs to replica " + op.id().replicaId() + ", this session is " + replicaId);
		}

		try {
			SubmitResult result = editor.submit(documentId, op);
			return switch (result) {
				case SubmitResult.Committed(long seq) -> OpResult.committed(id, seq);
				case SubmitResult.Duplicate(long seq) -> OpResult.duplicate(id, seq);
				case SubmitResult.Rejected(ApplyResult.MissingDependency missing) ->
					OpResult.rejected(id, Reason.MISSING_DEPENDENCY, missing.missing().toString());
				case SubmitResult.Rejected(ApplyResult reason) -> OpResult.rejected(id, Reason.INVALID, describe(reason));
			};
		} catch (DocumentNotFoundException e) {
			return OpResult.rejected(id, Reason.NO_SUCH_DOCUMENT, "document " + documentId + " does not exist");
		} catch (DataAccessException | CorruptLogException e) {
			// Nothing was committed for this op (Phase 4: a failure rolls back), so resending is safe.
			log.error("document {}: submitting {} failed", documentId, op, e);
			return OpResult.error(id, "the server could not process this op; nothing was committed");
		}
	}

	/**
	 * An inbound message that could not be read into an {@link OpBatch} or a document ID:
	 * unreadable JSON or an unknown op type (MessageConversionException), or a destination whose
	 * document ID is not a UUID (ConversionException, found by the first test run; not the
	 * MethodArgumentTypeMismatchException I first expected, which is kept for payload type mismatches).
	 */
	@MessageExceptionHandler({MessageConversionException.class, MethodArgumentTypeMismatchException.class,
		ConversionException.class})
	@SendToUser(destinations = "/queue/acks", broadcast = false)
	Ack unreadable(Exception e, @Header(SimpMessageHeaderAccessor.DESTINATION_HEADER) String destination) {
		return new Ack(documentIdIn(destination),
			List.of(OpResult.rejected(null, Reason.MALFORMED, "unreadable message: " + shorten(e.getMessage()))));
	}

	private static OpIdMessage idOf(OpMessage message) {
		return message == null ? null : message.id();
	}

	private static String describe(ApplyResult reason) {
		return reason instanceof ApplyResult.Invalid invalid ? invalid.reason() : reason.toString();
	}

	/** The document ID in {@code /app/docs/{id}/ops}, or null if it is not a valid UUID. */
	private static UUID documentIdIn(String destination) {
		if (destination == null) {
			return null;
		}
		Matcher matcher = DOCUMENT_IN_DESTINATION.matcher(destination);
		if (!matcher.find()) {
			return null;
		}
		try {
			return UUID.fromString(matcher.group(1));
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/** Exception messages can quote large parts of the input; keep replies small. */
	private static String shorten(String text) {
		if (text == null) {
			return "";
		}
		return text.length() <= 200 ? text : text.substring(0, 200) + "...";
	}
}
