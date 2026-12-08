package io.github.impranav14.collab.cluster;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends messages to the other instances over Redis Pub/Sub (D-062, D-064).
 *
 * <p>{@link #publish} is called inside a document's lock (op broadcasts, D-043), so it must never
 * wait for Redis. It serialises the payload, puts the message on a bounded queue and returns; one
 * background thread ({@code cluster-publisher}) takes messages in order and publishes them. So:
 * <ul>
 * <li>this instance's messages leave in the order they were published (one queue, one thread);</li>
 * <li>a slow or unreachable Redis never slows editing;</li>
 * <li>if the queue is full (Redis down for a long time), new messages are <b>dropped</b>. That is
 * safe only because nothing depends on Pub/Sub for correctness: clients notice gaps and silence and
 * catch up from the PostgreSQL log (D-065). Pub/Sub is at most once anyway: a subscriber that is
 * disconnected misses messages for good.</li>
 * </ul>
 *
 * <p>Messages still queued when the instance dies are lost, as are messages published while a
 * subscriber is disconnected: the "persist then publish" gap, covered by the same client catch-up.
 */
@Component
public class ClusterBus {

	private static final Logger log = LoggerFactory.getLogger(ClusterBus.class);

	/** The one shared channel (D-066). */
	public static final String CHANNEL = "collab:events";
	static final int QUEUE_CAPACITY = 10_000;
	private static final long LOG_EVERY_MILLIS = 10_000;

	private final StringRedisTemplate redis;
	private final JsonMapper json;
	private final InstanceId instanceId;
	private final BlockingQueue<String> queue;
	private final Thread publisher;
	private final AtomicLong dropped = new AtomicLong();
	private final AtomicLong lastLog = new AtomicLong();

	/**
	 * The constructor Spring uses. With more than one constructor Spring won't guess (it would look
	 * for a no-argument one and fail at startup), so this one is marked.
	 */
	@Autowired
	ClusterBus(StringRedisTemplate redis, JsonMapper json, InstanceId instanceId) {
		this(redis, json, instanceId, QUEUE_CAPACITY);
	}

	/** For tests: a small queue, to see it fill. */
	ClusterBus(StringRedisTemplate redis, JsonMapper json, InstanceId instanceId, int capacity) {
		this.redis = redis;
		this.json = json;
		this.instanceId = instanceId;
		this.queue = new ArrayBlockingQueue<>(capacity);
		this.publisher = Thread.ofPlatform().name("cluster-publisher").daemon(true).start(this::run);
	}

	/**
	 * Queues {@code payload} for delivery to {@code destination} on every other instance. Never blocks.
	 * The payload is serialised here, on the caller's thread, exactly as local subscribers receive it.
	 */
	public void publish(String destination, Object payload) {
		String message = json.writeValueAsString(
			new ClusterMessage(instanceId.value(), destination, json.writeValueAsString(payload)));
		if (!queue.offer(message)) {
			long count = dropped.incrementAndGet();
			rateLimitedWarn("cluster: publish queue full, dropped {} message(s) so far; clients catch up from the log", count);
		}
	}

	/** Messages dropped because the queue was full, since start. */
	long dropped() {
		return dropped.get();
	}

	private void run() {
		while (!Thread.currentThread().isInterrupted()) {
			String message;
			try {
				message = queue.take();
			} catch (InterruptedException e) {
				return;
			}
			try {
				redis.convertAndSend(CHANNEL, message);
			} catch (RuntimeException e) {
				// Lost for other instances; their clients catch up from the log.
				rateLimitedWarn("cluster: publishing to Redis failed (Redis unavailable?): {}", e.toString());
			}
		}
	}

	private void rateLimitedWarn(String format, Object argument) {
		long now = System.currentTimeMillis();
		long last = lastLog.get();
		if (now - last >= LOG_EVERY_MILLIS && lastLog.compareAndSet(last, now)) {
			log.warn(format, argument);
		}
	}

	@PreDestroy
	void stop() {
		publisher.interrupt();
	}
}
