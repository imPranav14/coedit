package io.github.impranav14.collab.cluster;

/**
 * One message on the shared Redis Pub/Sub channel {@code collab:events} (D-062, D-066):
 * "deliver {@code body} to {@code destination} on every other instance".
 *
 * <pre>
 * {"origin": "&lt;instance UUID&gt;", "destination": "/topic/docs/&lt;id&gt;", "body": "{\"seq\":5,\"op\":{...}}"}
 * </pre>
 *
 * <p>The bus is generic: it carries a STOMP destination and the exact JSON text that local
 * subscribers would have received, and never looks inside. So it knows nothing about ops or presence,
 * and {@code realtime} and {@code presence} depend on it rather than the other way round.
 *
 * @param origin      the publishing instance ({@link InstanceId}); its own relay ignores the message
 * @param destination the STOMP destination to deliver to, e.g. {@code /topic/docs/{id}/presence}
 * @param body        the message body, JSON text, forwarded byte for byte
 */
public record ClusterMessage(String origin, String destination, String body) {
}
