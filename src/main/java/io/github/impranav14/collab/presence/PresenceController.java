package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.LocalPresence.Key;
import io.github.impranav14.collab.presence.PresenceMessages.PresenceUpdate;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import io.github.impranav14.collab.realtime.ReplicaSessions;
import java.security.Principal;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.stereotype.Controller;

/**
 * Receives presence over STOMP: {@code SEND /app/docs/{documentId}/presence} with a
 * {@link PresenceUpdate}.
 *
 * <p>Runs on the same inbound threads as edits, and with preserved receive order one session's
 * frames are handled one after another, so this method must never wait on Redis (D-058). It only
 * <ol>
 * <li>checks the sender is the current session of its replica ID (D-049) and the update is valid;</li>
 * <li>records it as this instance's truth ({@link LocalPresence});</li>
 * <li>broadcasts it to the document's presence topic (in memory, immediate);</li>
 * <li>marks it for the background writer, which updates Redis.</li>
 * </ol>
 *
 * <p>No reply: presence is best effort. An invalid or stale update is dropped with a debug log; the
 * client's next update replaces it anyway.
 */
@Controller
class PresenceController {

	private static final Logger log = LoggerFactory.getLogger(PresenceController.class);

	private final ReplicaSessions replicaSessions;
	private final LocalPresence local;
	private final PresenceEvents events;
	private final PresenceWriter writer;

	PresenceController(ReplicaSessions replicaSessions, LocalPresence local, PresenceEvents events,
		PresenceWriter writer) {
		this.replicaSessions = replicaSessions;
		this.local = local;
		this.events = events;
		this.writer = writer;
	}

	@MessageMapping("/docs/{documentId}/presence")
	void presence(@DestinationVariable UUID documentId, @Payload PresenceUpdate update, Principal principal,
		@Header(SimpMessageHeaderAccessor.SESSION_ID_HEADER) String sessionId) {
		if (principal == null || !replicaSessions.isCurrent(principal.getName(), sessionId)) {
			log.debug("presence from superseded session {} dropped", sessionId);
			return;
		}
		try {
			update.validate();
		} catch (IllegalArgumentException e) {
			log.debug("invalid presence from {} dropped: {}", principal.getName(), e.getMessage());
			return;
		}
		Key key = new Key(documentId, principal.getName());
		StoredPresence state = StoredPresence.of(update, principal.getName(), sessionId, local.instanceId());
		if (!local.put(key, state)) {
			log.debug("stale presence version {} from {} dropped", update.version(), principal.getName());
			return;
		}
		events.update(documentId, state);
		writer.markDirty(key);
	}

	/** Unreadable JSON or a document ID that isn't a UUID: drop it, as for any invalid update. */
	@MessageExceptionHandler
	void unreadable(Exception e) {
		log.debug("unreadable presence message dropped: {}", e.toString());
	}
}
