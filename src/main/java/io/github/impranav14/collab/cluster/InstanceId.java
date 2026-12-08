package io.github.impranav14.collab.cluster;

import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * This running process's identity among the instances (Phase 7): a random UUID, new on every start.
 *
 * <p>Used to recognise our own messages coming back from the shared Pub/Sub channel
 * ({@link ClusterRelay}) and to label presence entries in Redis. Random rather than configured, so
 * two instances can never share one by mistake, and a restarted instance is a new one.
 */
@Component
public class InstanceId {

	private final String value = UUID.randomUUID().toString();

	public String value() {
		return value;
	}

	@Override
	public String toString() {
		return value;
	}
}
