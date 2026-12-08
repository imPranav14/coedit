package io.github.impranav14.collab.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * Two settings of the listener container that no behavioural test can see (found by mutation P6,
 * like publish order in Phase 5): clients tolerate reordering, so relaying on many threads would
 * pass every end-to-end test while costing extra catch-ups. Pinned here instead.
 */
class ClusterConfigurationTests {

	private final ClusterRelay relay = new ClusterRelay(new SimpMessagingTemplate((m, t) -> true),
		JsonMapper.builder().build(), new InstanceId());

	@Test
	void theContainerRelaysOnTheRelaysSingleThreadAndIsNotStartedBySpring() {
		RedisMessageListenerContainer container =
			new ClusterConfiguration().clusterListenerContainer(new LettuceConnectionFactory(), relay);

		assertThat(ReflectionTestUtils.getField(container, "taskExecutor"))
			.as("messages dispatched on the relay's one thread, in arrival order")
			.isSameAs(relay.executor());
		assertThat(container.isAutoStartup())
			.as("started in the background, so a missing Redis can't stop the app from starting")
			.isFalse();
		relay.destroy();
	}
}
