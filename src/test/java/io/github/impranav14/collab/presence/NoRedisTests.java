package io.github.impranav14.collab.presence;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.realtime.StompTestClient;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * The app with <b>no Redis at all</b> (README, docs/PRESENCE.md §7): it starts, edits work, live
 * presence still reaches everyone on the instance, and only the snapshot and health say Redis is
 * missing. Redis points at port 1 on localhost, where nothing listens, so connections are refused.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
	properties = {"spring.data.redis.host=localhost", "spring.data.redis.port=1"})
@AutoConfigureRestTestClient
@Import(NoRedisTests.PostgresOnly.class)
class NoRedisTests {

	@TestConfiguration(proxyBeanMethods = false)
	static class PostgresOnly {

		@Bean
		@ServiceConnection
		PostgreSQLContainer postgres() {
			return new PostgreSQLContainer("postgres:18.7-alpine");
		}
	}

	@LocalServerPort
	private int port;

	@Autowired
	private RestTestClient http;

	@Autowired
	private JdbcClient jdbc;

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	@Test
	void healthIsDownButReadinessIsUp() {
		http.get().uri("/actuator/health").exchange().expectStatus().isEqualTo(503);
		http.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();
	}

	@Test
	void editingAndLivePresenceWorkAndOnlyTheSnapshotFails() throws Exception {
		UUID doc = jdbc.sql("INSERT INTO documents (title) VALUES ('no redis') RETURNING id").query(UUID.class).single();
		try (StompTestClient alice = StompTestClient.connect(port, "alice"); StompTestClient bob = StompTestClient.connect(port, "bob")) {
			BlockingQueue<JsonNode> bobSees = bob.subscribeTo(PresenceEvents.topic(doc));
			bob.sync(doc);

			alice.send(doc, new LocalReplica("alice").insert(0, 'x'));
			assertThat(alice.nextAckJson().get("results").get(0).get("status").asString()).isEqualTo("committed");

			alice.sendRaw("/app/docs/" + doc + "/presence", """
				{"version": 1, "name": "Alice", "caret": {"id": null, "bias": "after"}}""");
			assertThat(StompTestClient.next(bobSees, "live presence without Redis").get("name").asString()).isEqualTo("Alice");
		}
		http.get().uri("/api/documents/{id}/presence", doc).exchange()
			.expectStatus().isEqualTo(503)
			.expectBody().jsonPath("$.title").isEqualTo("Presence unavailable");
	}
}
