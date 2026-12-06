package io.github.impranav14.collab.realtime;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.Map;

import io.github.impranav14.collab.crdt.OpId;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Takes the client's replica ID from the WebSocket URL, {@code /ws?replicaId=...} (D-048), during
 * the HTTP handshake, before any STOMP frame exists.
 *
 * <ul>
 * <li><b>Missing or invalid</b> (not {@code [A-Za-z0-9_-]{1,64}}): the HTTP upgrade is refused with
 * 400, so the WebSocket never opens and the client sees a clear connection failure.</li>
 * <li><b>Valid:</b> {@link Handler#determineUser} makes it the session's {@link Principal}, which
 * {@code /user/...} destinations route by and {@link OpsController} checks ops against.</li>
 * </ul>
 *
 * <p>Why the URL and not a STOMP CONNECT header (D-041's first version, Entry 067): refusing a
 * CONNECT means throwing from a channel interceptor, and {@code setPreserveReceiveOrder(true)},
 * which pipelining needs, wraps the inbound channel in a decorator that catches and logs that
 * exception. The client was never told and hung. Checking at the handshake avoids STOMP entirely.
 * (Browsers cannot set custom headers on a WebSocket, but can use the query string.)
 *
 * <p>The raw query value is validated without decoding: every valid replica ID consists of
 * characters that never need percent-encoding, so any encoded value is invalid anyway.
 * Not security: any client can claim any ID until Phase 9.
 */
@Component
class ReplicaHandshake implements HandshakeInterceptor {

	static final String QUERY_PARAMETER = "replicaId";
	private static final String ATTRIBUTE = ReplicaHandshake.class.getName() + ".replicaId";

	@Override
	public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
		Map<String, Object> attributes) throws Exception {
		String replicaId = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst(QUERY_PARAMETER);
		if (!OpId.isValidReplicaId(replicaId)) {
			response.setStatusCode(HttpStatus.BAD_REQUEST);
			response.getBody().write(("the WebSocket URL needs ?" + QUERY_PARAMETER + "= matching [A-Za-z0-9_-]{1,64}")
				.getBytes(StandardCharsets.UTF_8));
			return false;
		}
		attributes.put(ATTRIBUTE, replicaId);
		return true;
	}

	@Override
	public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
		Exception exception) {
		// nothing to do
	}

	/** Makes the replica ID validated by {@link #beforeHandshake} the WebSocket session's user. */
	static final class Handler extends DefaultHandshakeHandler {

		@Override
		protected Principal determineUser(ServerHttpRequest request, WebSocketHandler wsHandler,
			Map<String, Object> attributes) {
			return new ReplicaPrincipal((String) attributes.get(ATTRIBUTE));
		}
	}

	/** A session's identity: its replica ID. */
	record ReplicaPrincipal(String getName) implements Principal {
	}
}
