package io.github.impranav14.collab;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Gives integration tests a real PostgreSQL, the same image as compose.yaml (D-019).
 *
 * <p>The container is a Spring bean, so it lives as long as the Spring test context: Spring
 * starts it before the DataSource is created and stops it when the context closes. Spring
 * caches test contexts and reuses one for every test class with identical configuration,
 * so those classes share one container. A class with different configuration gets its own
 * context, and therefore its own container.
 *
 * <p>{@code @ServiceConnection} makes Boot read the container's JDBC URL, user and password
 * and use them instead of the {@code spring.datasource.*} properties.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgres() {
		return new PostgreSQLContainer("postgres:18.7-alpine");
	}

}
