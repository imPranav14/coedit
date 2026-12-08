package io.github.impranav14.collab.cluster;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeTypeUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receives other instances' messages from {@code collab:events} and delivers each to this
 * instance's subscribers (D-062, D-067).
 *
 * <ul>
 * <li><b>Our own messages are ignored</b>: this instance already delivered them locally, inside the
 * document lock (D-043).</li>
 * <li><b>Forwarded unchanged</b>: the body is the exact JSON the publishing instance's subscribers
 * got, sent as {@code application/json} bytes without re-serialising.</li>
 * <li><b>One thread</b> ({@link #executor()}): Spring's listener container would otherwise hand each
 * message to a new thread, and two messages from one instance could overtake each other.</li>
 * <li><b>Relayed as received</b> (D-067): messages from two instances may interleave out of seq
 * order; clients hold, fetch and ignore as for any gap.</li>
 * </ul>
 *
 * <p>The relay does <b>not</b> update this instance's cached documents: they catch up from the log
 * when next used (D-063), so a message lost here never makes a cache wrong.
 */
@Component
public class ClusterRelay implements MessageListener, DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(ClusterRelay.class);

	private final SimpMessagingTemplate messaging;
	private final JsonMapper json;
	private final InstanceId instanceId;
	private final ExecutorService executor = Executors.newSingleThreadExecutor(
		Thread.ofPlatform().name("cluster-relay").daemon(true).factory());

	ClusterRelay(SimpMessagingTemplate messaging, JsonMapper json, InstanceId instanceId) {
		this.messaging = messaging;
		this.json = json;
		this.instanceId = instanceId;
	}

	/** The single thread the listener container delivers messages on. */
	ExecutorService executor() {
		return executor;
	}

	@Override
	public void onMessage(Message message, byte[] pattern) {
		ClusterMessage received;
		try {
			received = json.readValue(message.getBody(), ClusterMessage.class);
		} catch (JacksonException e) {
			log.warn("cluster: unreadable message on {} ignored: {}", ClusterBus.CHANNEL, e.getOriginalMessage());
			return;
		}
		if (instanceId.value().equals(received.origin()) || received.destination() == null || received.body() == null) {
			return;
		}
		SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
		headers.setContentType(MimeTypeUtils.APPLICATION_JSON);
		headers.setLeaveMutable(true);
		messaging.send(received.destination(),
			MessageBuilder.createMessage(received.body().getBytes(StandardCharsets.UTF_8), headers.getMessageHeaders()));
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
	}
}
