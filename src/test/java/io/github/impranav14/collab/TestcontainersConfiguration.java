package io.github.impranav14.collab;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Gives integration tests a real PostgreSQL (D-019) and, since Phase 6, a real Redis, the same
 * images as compose.yaml.
 *
 * <p>Each container is a Spring bean, so it lives as long as the Spring test context: Spring
 * starts it before the beans that use it are created and stops it when the context closes. Spring
 * caches test contexts and reuses one for every test class with identical configuration,
 * so those classes share one container. A class with different configuration gets its own
 * context, and therefore its own containers.
 *
 * <p>{@code @ServiceConnection} makes Boot read a container's address (and, for PostgreSQL, the
 * credentials) and use them instead of the {@code spring.datasource.*} / {@code spring.data.redis.*}
 * properties.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	/** The Redis image of compose.yaml; it listens on 6379 inside the container. */
	public static final String REDIS_IMAGE = "redis:8.12.0-alpine";

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgres() {
		return new PostgreSQLContainer("postgres:18.7-alpine");
	}

	/**
	 * A plain container, not the {@code com.redis} Testcontainers module: Boot recognises a
	 * {@link GenericContainer} as Redis from the {@code name} given to {@code @ServiceConnection}
	 * (or the image name), so no extra dependency is needed (D-061).
	 */
	@Bean
	@ServiceConnection(name = "redis")
	GenericContainer<?> redis() {
		return new GenericContainer<>(REDIS_IMAGE).withExposedPorts(6379);
	}

}
