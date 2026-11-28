package io.github.impranav14.collab;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Starts the whole application on a random free port and calls it over real HTTP,
 * so these tests prove that Tomcat is listening, not only that the context starts.
 * Since Phase 2 the app needs PostgreSQL to start; {@link IntegrationTest} provides one.
 */
@IntegrationTest
class HealthEndpointTests {

	// JUnit, not Spring, creates test instances, so field injection is the usual idiom here.
	// Production classes use constructor injection.
	@Autowired
	private RestTestClient client;

	@Test
	void healthReportsUpOverRealHttp() {
		client.get().uri("/actuator/health")
			.exchange()
			.expectStatus().isOk()
			.expectBody().jsonPath("$.status").isEqualTo("UP");
	}

	@Test
	void actuatorEndpointsOtherThanHealthAreNotExposed() {
		// env would leak configuration (including any secrets in environment variables).
		client.get().uri("/actuator/env")
			.exchange()
			.expectStatus().isNotFound();
	}

}
