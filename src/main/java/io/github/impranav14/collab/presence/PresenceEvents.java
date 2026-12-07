package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.PresenceMessages.Left;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import java.util.UUID;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes presence events to {@code /topic/docs/{documentId}/presence} on this instance's broker
 * (Phase 6: one instance; Phase 7 adds delivery to other instances).
 *
 * <p>Publishing only hands the message to the broker; it never waits for Redis or for any client.
 */
@Component
class PresenceEvents {

	private final SimpMessagingTemplate messaging;

	PresenceEvents(SimpMessagingTemplate messaging) {
		this.messaging = messaging;
	}

	static String topic(UUID documentId) {
		return "/topic/docs/" + documentId + "/presence";
	}

	void update(UUID documentId, StoredPresence state) {
		messaging.convertAndSend(topic(documentId), state.toEvent());
	}

	/**
	 * @param version the last version known for the participant on a clean disconnect; null when its
	 *                lease lapsed (it may come back with the same version, which must not be refused)
	 */
	void left(UUID documentId, String replicaId, Long version) {
		messaging.convertAndSend(topic(documentId), new Left(replicaId, version));
	}
}
