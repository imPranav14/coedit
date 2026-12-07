package io.github.impranav14.collab.realtime;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * STOMP over WebSocket (Phase 5).
 *
 * <ul>
 * <li>Clients open a WebSocket at {@code /ws?replicaId=...} ({@link ReplicaHandshake}) and speak
 * STOMP over it.</li>
 * <li>{@code SEND /app/...} goes to {@code @MessageMapping} methods ({@link OpsController}).</li>
 * <li>{@code /topic/...} and {@code /queue/...} go to Spring's in-memory broker, which fans messages
 * out to subscribers (D-043; one instance; Phase 7 adds cross-instance delivery).</li>
 * <li>{@code /user/queue/...} reaches one user, here one replica ID.</li>
 * </ul>
 *
 * <p><b>Order.</b> Frames to and from clients pass through thread pools, which by themselves do not
 * keep order. Two flags restore it per session:
 * <ul>
 * <li>{@code setPreserveReceiveOrder}: one session's frames are handled one at a time, in the order
 * received. Pipelined ops reach the editor in the order sent (the Phase 5 debt from Entry 053), and
 * a SUBSCRIBE is in place before a SEND sent after it is handled. Side effect: exceptions thrown by
 * inbound channel interceptors are logged and swallowed, which is why the replica ID is checked at
 * the handshake, not on CONNECT (Entry 067).</li>
 * <li>{@code setPreservePublishOrder}: each client receives messages in the order they were
 * published, so broadcasts published in seq order (D-043) arrive in seq order.</li>
 * </ul>
 *
 * <p><b>Heartbeats</b> (Phase 6, D-061): every {@code collab.stomp.heartbeat} (10 s) in both
 * directions. Without them a connection whose other end vanished (laptop lid closed, network
 * gone) looks open until TCP gives up, which can take many minutes; with them, the broker closes a
 * session that has gone silent, Spring publishes {@code SessionDisconnectEvent}, and presence
 * removes the participant. The broker sends and checks heartbeats on a {@code TaskScheduler}; it
 * reuses the {@code messageBrokerTaskScheduler} bean that {@code @EnableWebSocketMessageBroker}
 * defines, injected lazily because that bean is created by the same configuration being set up here.
 *
 * <p>Not yet: rate limits (Phase 9), origin restrictions beyond
 * Spring's same-origin default (Phase 9).
 */
@Configuration
@EnableWebSocketMessageBroker
class StompConfig implements WebSocketMessageBrokerConfigurer {

	/**
	 * Largest inbound message: 64 KiB, at both layers. Spring's STOMP limit defaults to 64 KiB, but
	 * the servlet container's own WebSocket buffer defaults to 8 KiB (Tomcat 11.0.27, measured), and
	 * a bigger frame makes the container close the session before STOMP ever sees it. Found by the
	 * Phase 5 testing pass: a 400-op batch (~47 KB, the browser's batch size) closed the connection.
	 * Both limits are set here so they agree and are visible.
	 */
	static final int MAX_MESSAGE_BYTES = 64 * 1024;

	private final ReplicaHandshake replicaHandshake;
	private final TaskScheduler brokerScheduler;
	private final Duration heartbeat;

	StompConfig(ReplicaHandshake replicaHandshake,
		@Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler brokerScheduler,
		@Value("${collab.stomp.heartbeat}") Duration heartbeat) {
		this.replicaHandshake = replicaHandshake;
		this.brokerScheduler = brokerScheduler;
		this.heartbeat = heartbeat;
	}

	@Override
	public void registerStompEndpoints(StompEndpointRegistry registry) {
		registry.addEndpoint("/ws")
			.addInterceptors(replicaHandshake)
			.setHandshakeHandler(new ReplicaHandshake.Handler());
		// On the registry, not the endpoint: it applies to every STOMP session of this handler.
		registry.setPreserveReceiveOrder(true);
	}

	@Override
	public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
		registration.setMessageSizeLimit(MAX_MESSAGE_BYTES);
	}

	/** The container's WebSocket buffers (Tomcat's default is 8 KiB), raised to the STOMP limit. */
	@Bean
	ServletServerContainerFactoryBean webSocketContainer() {
		var container = new ServletServerContainerFactoryBean();
		container.setMaxTextMessageBufferSize(MAX_MESSAGE_BYTES);
		container.setMaxBinaryMessageBufferSize(MAX_MESSAGE_BYTES);
		return container;
	}

	@Override
	public void configureMessageBroker(MessageBrokerRegistry registry) {
		long millis = heartbeat.toMillis();
		registry.enableSimpleBroker("/topic", "/queue")
			// {how often the server sends, how often it expects the client to}; the client proposes its
			// own pair in CONNECT and each direction uses the larger value of the two.
			.setHeartbeatValue(new long[] {millis, millis})
			.setTaskScheduler(brokerScheduler);
		registry.setApplicationDestinationPrefixes("/app");
		registry.setUserDestinationPrefix("/user");
		registry.setPreservePublishOrder(true);
	}
}
