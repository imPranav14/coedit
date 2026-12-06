package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.web.socket.messaging.StompSubProtocolHandler;
import org.springframework.web.socket.messaging.SubProtocolWebSocketHandler;

/**
 * The two ordering flags, read from the live beans (white-box).
 *
 * <p>Why a configuration test: the behavioural tests cannot reliably catch either flag being
 * removed. Measured: with publish order switched off, the 100-broadcast test still passed in 4 of
 * 4 runs, because each broadcast is published after its own COMMIT (about a millisecond apart)
 * while the outbound pool delivers in microseconds, so two deliveries to one client are almost
 * never in flight together. The reordering it prevents needs bursts this test suite does not
 * produce. Receive order was caught once by the pipelining test, but that too depends on timing.
 */
@IntegrationTest
class StompConfigTests {

	@Autowired
	private SimpleBrokerMessageHandler broker;

	@Autowired
	private SubProtocolWebSocketHandler webSocketHandler;

	@Test
	void eachClientReceivesInPublicationOrder() {
		assertThat(broker.isPreservePublishOrder()).isTrue();
	}

	@Test
	void eachSessionsFramesAreHandledInTheOrderReceived() {
		assertThat(webSocketHandler.getProtocolHandlers())
			.singleElement()
			.isInstanceOfSatisfying(StompSubProtocolHandler.class,
				stomp -> assertThat(stomp.isPreserveReceiveOrder()).isTrue());
	}
}
