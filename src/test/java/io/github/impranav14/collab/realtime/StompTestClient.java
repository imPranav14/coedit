package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.github.impranav14.collab.crdt.Operation;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;
import io.github.impranav14.collab.realtime.Messages.Ack;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpBatch;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.converter.AbstractMessageConverter;
import org.springframework.messaging.converter.CompositeMessageConverter;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A real STOMP client for tests: a WebSocket connection to the running app, speaking STOMP, as a
 * browser would. Everything received is kept as a JSON tree, so tests can check the exact wire
 * format and also read it as records.
 *
 * <p>Waiting is always "until a message arrives" ({@code poll} with a generous timeout that only
 * matters when something is broken), never "for a fixed time".
 */
public final class StompTestClient implements AutoCloseable {

	private static final JsonMapper json = JsonMapper.builder().build();
	private static final long WAIT_SECONDS = 10;

	private final WebSocketStompClient client;
	private final StompSession session;
	private final BlockingQueue<JsonNode> acks = new LinkedBlockingQueue<>();

	private StompTestClient(WebSocketStompClient client, StompSession session) {
		this.client = client;
		this.session = session;
	}

	/** Connects with the given replica ID and subscribes to this session's acks. */
	public static StompTestClient connect(int port, String replicaId) throws Exception {
		WebSocketStompClient client = newClient();
		StompSession session = connectAsync(client, port, replicaId).get(WAIT_SECONDS, TimeUnit.SECONDS);
		var testClient = new StompTestClient(client, session);
		session.subscribe("/user/queue/acks", testClient.collectInto(testClient.acks));
		return testClient;
	}

	/** A connection attempt that may be refused at the handshake; the caller inspects the outcome. */
	static CompletableFuture<StompSession> attemptConnect(int port, String replicaId) {
		return connectAsync(newClient(), port, replicaId);
	}

	private static WebSocketStompClient newClient() {
		// The client side has the same container default as the server (8 KiB); an ack for a full
		// 400-op batch is ~30 KB, so raise it like the server's (StompConfig.MAX_MESSAGE_BYTES).
		// Browsers have no such limit.
		WebSocketContainer container = ContainerProvider.getWebSocketContainer();
		container.setDefaultMaxTextMessageBufferSize(StompConfig.MAX_MESSAGE_BYTES);
		var client = new WebSocketStompClient(new StandardWebSocketClient(container));
		client.setMessageConverter(new CompositeMessageConverter(List.of(new RawJsonConverter(), new JacksonJsonMessageConverter())));
		return client;
	}

	/**
	 * Connects to {@code /ws?replicaId=...} (D-048). The URL is a template, so the value is
	 * percent-encoded exactly once; no replica ID means no query parameter at all.
	 */
	private static CompletableFuture<StompSession> connectAsync(WebSocketStompClient client, int port, String replicaId) {
		var handler = new StompSessionHandlerAdapter() {
		};
		if (replicaId == null) {
			return client.connectAsync("ws://localhost:{port}/ws", new WebSocketHttpHeaders(), new StompHeaders(), handler, port);
		}
		return client.connectAsync("ws://localhost:{port}/ws?" + ReplicaHandshake.QUERY_PARAMETER + "={replicaId}",
			new WebSocketHttpHeaders(), new StompHeaders(), handler, port, replicaId);
	}

	/** Subscribes to a document's broadcasts; returns the queue they arrive in, as JSON. */
	BlockingQueue<JsonNode> subscribe(UUID documentId) {
		return subscribeTo(BroadcastingCommitListener.topic(documentId));
	}

	/** Subscribes to any destination (Phase 6: presence topics); messages arrive as JSON. */
	public BlockingQueue<JsonNode> subscribeTo(String destination) {
		BlockingQueue<JsonNode> queue = new LinkedBlockingQueue<>();
		session.subscribe(destination, collectInto(queue));
		return queue;
	}

	public void send(UUID documentId, Operation... ops) {
		List<OpMessage> messages = java.util.Arrays.stream(ops).map(OpMessage::from).toList();
		session.send("/app/docs/" + documentId + "/ops", new OpBatch(messages));
	}

	/** Sends exactly these bytes as a JSON message, for malformed-input tests. */
	public void sendRaw(String destination, String jsonText) {
		session.send(destination, new RawJson(jsonText));
	}

	/** The next ack for this session, as JSON (fails if none arrives). */
	public JsonNode nextAckJson() throws InterruptedException {
		return next(acks, "ack");
	}

	Ack nextAck() throws InterruptedException {
		return json.treeToValue(nextAckJson(), Ack.class);
	}

	/**
	 * A barrier: sends an empty batch and waits for its ack. This session's frames are handled in
	 * the order sent (setPreserveReceiveOrder), so once the ack is back, every SUBSCRIBE this client
	 * sent earlier is registered. And since each client receives in publication order, anything
	 * published to this client before the barrier's ack has already arrived.
	 */
	public void sync(UUID documentId) throws InterruptedException {
		send(documentId);
		Ack ack = nextAck();
		assertThat(ack.results()).as("barrier ack (empty batch)").isEmpty();
	}

	public static JsonNode next(BlockingQueue<JsonNode> queue, String what) throws InterruptedException {
		JsonNode node = queue.poll(WAIT_SECONDS, TimeUnit.SECONDS);
		assertThat(node).as("expected a %s within %d s", what, WAIT_SECONDS).isNotNull();
		return node;
	}

	static Broadcast nextBroadcast(BlockingQueue<JsonNode> queue) throws InterruptedException {
		return toBroadcast(next(queue, "broadcast"));
	}

	static Broadcast toBroadcast(JsonNode node) {
		return json.treeToValue(node, Broadcast.class);
	}

	public boolean isConnected() {
		return session.isConnected();
	}

	@Override
	public void close() {
		if (session.isConnected()) {
			session.disconnect();
		}
		client.stop();
	}

	private StompFrameHandler collectInto(BlockingQueue<JsonNode> queue) {
		return new StompFrameHandler() {
			@Override
			public Type getPayloadType(StompHeaders headers) {
				return JsonNode.class;
			}

			@Override
			public void handleFrame(StompHeaders headers, Object payload) {
				queue.add((JsonNode) payload);
			}
		};
	}

	/** Text sent byte for byte as {@code application/json}, bypassing Jackson. */
	record RawJson(String text) {
	}

	private static final class RawJsonConverter extends AbstractMessageConverter {

		RawJsonConverter() {
			super(MimeTypeUtils.APPLICATION_JSON);
		}

		@Override
		protected boolean supports(Class<?> clazz) {
			return clazz == RawJson.class;
		}

		@Override
		protected boolean canConvertFrom(org.springframework.messaging.Message<?> message, Class<?> targetClass) {
			return false; // only for sending
		}

		@Override
		protected Object convertToInternal(Object payload, MessageHeaders headers, Object conversionHint) {
			return ((RawJson) payload).text().getBytes(StandardCharsets.UTF_8);
		}
	}
}
