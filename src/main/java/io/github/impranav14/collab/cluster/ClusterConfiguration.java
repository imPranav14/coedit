package io.github.impranav14.collab.cluster;

import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Subscribes {@link ClusterRelay} to {@code collab:events}.
 *
 * <p>{@link RedisMessageListenerContainer} holds a dedicated subscriber connection (a connection in
 * subscribe mode can't run other commands) and, once subscribed, resubscribes by itself after Redis
 * comes back. Messages published while it was unsubscribed are gone: Pub/Sub keeps nothing.
 *
 * <p><b>Not started by Spring.</b> Left to Spring, the container subscribes during startup and,
 * if Redis is unreachable, <em>aborts the application's startup</em> (found by the Phase 7 testing
 * pass: the no-Redis and restart tests failed). Editing must not depend on Redis (Phase 6), so
 * {@link Subscriber} starts the container from a background thread and retries until Redis answers.
 */
@Configuration(proxyBeanMethods = false)
class ClusterConfiguration {

	static final long RETRY_MILLIS = 5_000;

	@Bean
	RedisMessageListenerContainer clusterListenerContainer(RedisConnectionFactory connectionFactory, ClusterRelay relay) {
		var container = new RedisMessageListenerContainer();
		container.setConnectionFactory(connectionFactory);
		container.setTaskExecutor(relay.executor()); // one thread: messages relayed in arrival order
		container.addMessageListener(relay, new ChannelTopic(ClusterBus.CHANNEL));
		container.setAutoStartup(false);
		return container;
	}

	@Bean
	Subscriber clusterSubscriber(RedisMessageListenerContainer clusterListenerContainer) {
		return new Subscriber(clusterListenerContainer);
	}

	/** Starts the listener container in the background once the app is up, retrying while Redis is down. */
	static final class Subscriber implements SmartLifecycle {

		private static final Logger log = LoggerFactory.getLogger(Subscriber.class);

		private final RedisMessageListenerContainer container;
		private volatile Thread thread;

		Subscriber(RedisMessageListenerContainer container) {
			this.container = container;
		}

		@Override
		public void start() {
			thread = Thread.ofPlatform().name("cluster-subscriber").daemon(true).start(this::subscribe);
		}

		private void subscribe() {
			boolean warned = false;
			while (!Thread.currentThread().isInterrupted()) {
				try {
					container.start();
					if (container.isRunning()) {
						if (warned) {
							log.info("cluster: subscribed to {} after Redis became reachable", ClusterBus.CHANNEL);
						}
						return;
					}
				} catch (RuntimeException e) {
					if (!warned) {
						log.warn("cluster: cannot subscribe to {} yet (Redis unavailable?); retrying every {} s."
							+ " Editing works; other instances' changes arrive through log catch-up meanwhile: {}",
							ClusterBus.CHANNEL, RETRY_MILLIS / 1000, e.toString());
						warned = true;
					}
				}
				try {
					TimeUnit.MILLISECONDS.sleep(RETRY_MILLIS);
				} catch (InterruptedException e) {
					return;
				}
			}
		}

		/** Whether the subscription is in place (for tests and diagnostics). */
		boolean subscribed() {
			return container.isRunning();
		}

		@Override
		public void stop() {
			Thread current = thread;
			if (current != null) {
				current.interrupt();
			}
		}

		@Override
		public boolean isRunning() {
			Thread current = thread;
			return current != null && current.isAlive();
		}
	}
}
