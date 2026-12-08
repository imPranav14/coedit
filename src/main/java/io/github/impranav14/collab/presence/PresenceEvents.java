package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.cluster.ClusterBus;
import io.github.impranav14.collab.presence.PresenceMessages.Left;
import io.github.impranav14.collab.presence.PresenceMessages.PresenceEvent;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import java.util.UUID;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes presence events to {@code /topic/docs/{documentId}/presence}: on this instance's broker
 * at once, and to the other instances through {@link ClusterBus} (Phase 7).
 *
 * <p>Publishing only hands the message to the broker; it never waits for Redis or for any client.
 */
@Component
class PresenceEvents {

	private final SimpMessagingTemplate messaging;
	private final ClusterBus bus;

	PresenceEvents(SimpMessagingTemplate messaging, ClusterBus bus) {
		this.messaging = messaging;
		this.bus = bus;
	}

	private void send(UUID documentId, PresenceEvent event) {
		messaging.convertAndSend(topic(documentId), event);
		bus.publish(topic(documentId), event);
	}

	static String topic(UUID documentId) {
		return "/topic/docs/" + documentId + "/presence";
	}

	void update(UUID documentId, StoredPresence state) {
		send(documentId, state.toEvent());
	}

	/**
	 * @param version the last version known for the participant on a clean disconnect; null when its
	 *                lease lapsed (it may come back with the same version, which must not be refused)
	 */
	void left(UUID documentId, String replicaId, Long version) {
		send(documentId, new Left(replicaId, version));
	}
}
