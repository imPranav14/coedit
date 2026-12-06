package io.github.impranav14.collab.realtime;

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
 */
@Component
class BroadcastingCommitListener implements CommitListener {

	private final SimpMessagingTemplate messaging;

	BroadcastingCommitListener(SimpMessagingTemplate messaging) {
		this.messaging = messaging;
	}

	static String topic(UUID documentId) {
		return "/topic/docs/" + documentId;
	}

	@Override
	public void committed(UUID documentId, long seq, Operation op) {
		messaging.convertAndSend(topic(documentId), new Broadcast(seq, OpMessage.from(op)));
	}
}
