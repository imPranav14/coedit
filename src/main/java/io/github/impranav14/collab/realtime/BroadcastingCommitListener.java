package io.github.impranav14.collab.realtime;

import io.github.impranav14.collab.cluster.ClusterBus;
import java.util.UUID;

import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.document.CommitListener;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

/**
 * Announces every newly committed op to the document's subscribers:
 * {@code /topic/docs/{documentId}} ← {@code {"seq": N, "op": {...}}}.
 *
 * <p>{@link io.github.impranav14.collab.document.DocumentEditor} calls this after COMMIT and under
 * the document's lock, so broadcasts are published in seq order (D-043). Publishing only hands the
 * message to the broker, which queues it for each subscriber's connection; it does not wait for any
 * client, so holding the lock this long is fine.
 *
 * <p>Since Phase 7 the same broadcast also goes to the other instances through {@link ClusterBus}
 * (D-062), which only queues it: Redis is never waited on inside the lock (D-064).
 */
@Component
class BroadcastingCommitListener implements CommitListener {

	private final SimpMessagingTemplate messaging;
	private final ClusterBus bus;

	BroadcastingCommitListener(SimpMessagingTemplate messaging, ClusterBus bus) {
		this.messaging = messaging;
		this.bus = bus;
	}

	static String topic(UUID documentId) {
		return "/topic/docs/" + documentId;
	}

	@Override
	public void committed(UUID documentId, long seq, Operation op) {
		Broadcast broadcast = new Broadcast(seq, OpMessage.from(op));
		messaging.convertAndSend(topic(documentId), broadcast);
		bus.publish(topic(documentId), broadcast);
	}
}
