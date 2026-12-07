package io.github.impranav14.collab.realtime;

import java.security.Principal;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionConnectEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

/**
 * Which STOMP session is currently allowed to submit for each replica ID: <b>the newest one</b>
 * (D-049).
 *
 * <p>After a network drop the server often does not notice the old connection is dead for a long
 * time (no heartbeats yet). Refusing the reconnecting tab for that whole window (D-041's first
 * version) would block it. So the latest CONNECT for an ID becomes current, and older sessions
 * with that ID can no longer submit ({@link #isCurrent}). There is still at most one
 * <em>submitting</em> session per replica ID (A-1).
 *
 * <p>The replica ID itself comes from the handshake ({@link ReplicaHandshake}); Spring publishes
 * the session's user with each connect and disconnect event.
 */
@Component
public class ReplicaSessions {

	private static final Logger log = LoggerFactory.getLogger(ReplicaSessions.class);

	/** Replica ID → the ID of the session currently allowed to submit for it. */
	private final ConcurrentHashMap<String, String> currentSession = new ConcurrentHashMap<>();

	/**
	 * Published when a CONNECT frame is received, on the thread reading that connection, so before
	 * any later frame of the same connection (such as its first SEND) is even read.
	 */
	@EventListener
	void onConnect(SessionConnectEvent event) {
		Principal user = event.getUser();
		String sessionId = SimpMessageHeaderAccessor.getSessionId(event.getMessage().getHeaders());
		if (user == null || sessionId == null) {
			return; // cannot happen after ReplicaHandshake; such a session can never submit
		}
		String previous = currentSession.put(user.getName(), sessionId);
		if (previous != null && !previous.equals(sessionId)) {
			log.info("replica {}: session {} replaces session {}", user.getName(), sessionId, previous);
		}
	}

	/** Forget a session when it ends, unless a newer one has already taken over its replica ID. */
	@EventListener
	void onDisconnect(SessionDisconnectEvent event) {
		Principal user = event.getUser();
		if (user != null) {
			currentSession.remove(user.getName(), event.getSessionId());
		}
	}

	/** Whether {@code sessionId} is the session currently allowed to submit for {@code replicaId}. */
	public boolean isCurrent(String replicaId, String sessionId) {
		return sessionId != null && sessionId.equals(currentSession.get(replicaId));
	}
}
