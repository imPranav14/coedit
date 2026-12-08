package io.github.impranav14.collab.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@link ClusterBus} with a fake Redis template whose first send can be held (D-064). */
class ClusterBusTests {

	private static final JsonMapper json = JsonMapper.builder().build();

	/** Records what would be published; can hold the first send and fail on request. */
	static final class FakeRedis extends StringRedisTemplate {

		final List<String> sent = Collections.synchronizedList(new ArrayList<>());
		final CountDownLatch firstSendEntered = new CountDownLatch(1);
		volatile CountDownLatch hold;
		volatile RuntimeException failNext;

		@Override
		public Long convertAndSend(String channel, Object message) {
			assertThat(channel).isEqualTo(ClusterBus.CHANNEL);
			firstSendEntered.countDown();
			CountDownLatch h = hold;
			if (h != null) {
				hold = null;
				await(h);
			}
			RuntimeException fail = failNext;
			if (fail != null) {
				failNext = null;
				throw fail;
			}
			sent.add((String) message);
			return 1L;
		}
	}

	private final InstanceId me = new InstanceId();
	private final FakeRedis redis = new FakeRedis();
	private ClusterBus bus;

	@AfterEach
	void stop() {
		if (bus != null) {
			bus.stop();
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).as("latch").isTrue();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void until(int sentCount) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (redis.sent.size() < sentCount) {
			assertThat(System.nanoTime()).as("waiting for %d sends", sentCount).isLessThan(deadline);
			Thread.sleep(5);
		}
	}

	@Test
	void aMessageCarriesTheOriginTheDestinationAndTheExactPayloadJson() throws InterruptedException {
		bus = new ClusterBus(redis, json, me);
		bus.publish("/topic/docs/d", Map.of("seq", 5));
		until(1);

		JsonNode message = json.readTree(redis.sent.get(0));
		assertThat(message.get("origin").asString()).isEqualTo(me.value());
		assertThat(message.get("destination").asString()).isEqualTo("/topic/docs/d");
		assertThat(message.get("body").asString()).isEqualTo("{\"seq\":5}");
	}

	@Test
	void messagesLeaveInTheOrderTheyWerePublished() throws InterruptedException {
		bus = new ClusterBus(redis, json, me);
		for (int i = 0; i < 200; i++) {
			bus.publish("/topic/x", i);
		}
		until(200);
		for (int i = 0; i < 200; i++) {
			assertThat(json.readTree(redis.sent.get(i)).get("body").asString()).isEqualTo(Integer.toString(i));
		}
	}

	@Test
	void publishNeverWaitsForRedisAndDropsWhatDoesNotFit() throws InterruptedException {
		bus = new ClusterBus(redis, json, me, 5);
		CountDownLatch release = new CountDownLatch(1);
		redis.hold = release;
		bus.publish("/t", 0);
		await(redis.firstSendEntered);                       // the publisher thread is stuck in Redis

		long start = System.nanoTime();
		for (int i = 1; i <= 8; i++) {
			bus.publish("/t", i);                            // 5 fit in the queue, 3 don't
		}
		long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		assertThat(millis).as("publish returned at once while Redis hung").isLessThan(500);
		assertThat(bus.dropped()).isEqualTo(3);

		release.countDown();
		until(6);
		Thread.sleep(50);
		assertThat(redis.sent).hasSize(6);
		assertThat(redis.sent.stream().map(m -> json.readTree(m).get("body").asString()))
			.containsExactly("0", "1", "2", "3", "4", "5");
	}

	@Test
	void aFailedSendIsSkippedAndTheNextMessageStillGoes() throws InterruptedException {
		bus = new ClusterBus(redis, json, me);
		redis.failNext = new QueryTimeoutException("Redis timed out");
		bus.publish("/t", "lost");
		bus.publish("/t", "kept");
		until(1);
		assertThat(json.readTree(redis.sent.get(0)).get("body").asString()).isEqualTo("\"kept\"");
	}
}
