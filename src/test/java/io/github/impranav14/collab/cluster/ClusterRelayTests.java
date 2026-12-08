package io.github.impranav14.collab.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.util.MimeTypeUtils;
import tools.jackson.databind.json.JsonMapper;

/** {@link ClusterRelay} with a recording channel standing in for the local broker. */
class ClusterRelayTests {

	private static final JsonMapper json = JsonMapper.builder().build();

	private final InstanceId me = new InstanceId();
	private final List<Message<?>> delivered = new ArrayList<>();
	private final MessageChannel broker = (message, timeout) -> delivered.add(message);
	private final ClusterRelay relay = new ClusterRelay(new SimpMessagingTemplate(broker), json, me);

	private void receive(String origin, String destination, String body) {
		String text = json.writeValueAsString(new ClusterMessage(origin, destination, body));
		relay.onMessage(new DefaultMessage(ClusterBus.CHANNEL.getBytes(StandardCharsets.UTF_8),
			text.getBytes(StandardCharsets.UTF_8)), null);
	}

	@Test
	void anotherInstancesMessageIsDeliveredLocallyByteForByteAsJson() {
		String body = "{\"seq\":7,\"op\":{\"type\":\"insert\",\"codePoint\":128512}}";
		receive("another-instance", "/topic/docs/d", body);

		assertThat(delivered).hasSize(1);
		Message<?> message = delivered.get(0);
		assertThat(new String((byte[]) message.getPayload(), StandardCharsets.UTF_8)).isEqualTo(body);
		assertThat(SimpMessageHeaderAccessor.getDestination(message.getHeaders())).isEqualTo("/topic/docs/d");
		assertThat(message.getHeaders().get(MessageHeaders.CONTENT_TYPE).toString())
			.isEqualTo(MimeTypeUtils.APPLICATION_JSON.toString());
	}

	@Test
	void ourOwnMessagesAreIgnored() {
		receive(me.value(), "/topic/docs/d", "{}");
		assertThat(delivered).isEmpty();
	}

	@Test
	void unreadableOrIncompleteMessagesAreIgnoredNotFatal() {
		assertThatCode(() -> relay.onMessage(new DefaultMessage(new byte[0], "{not json".getBytes(StandardCharsets.UTF_8)), null))
			.doesNotThrowAnyException();
		receive("other", null, "{}");
		receive("other", "/topic/x", null);
		assertThat(delivered).isEmpty();
	}
}
