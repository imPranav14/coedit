package io.github.impranav14.collab;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * The one configuration every integration test uses: the full app on a random port, a
 * RestTestClient for real HTTP calls, and the Testcontainers PostgreSQL.
 *
 * <p>Why it exists: Spring caches a test context per distinct configuration. When two test
 * classes differed by a single annotation, each got its own context and its own Postgres
 * container (journal Entry 017). Using this annotation everywhere keeps the configurations
 * identical, so all classes share one context and one container. A class that adds its own
 * configuration (for example {@code @MockitoBean} or {@code @TestPropertySource}) still gets
 * a separate context.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {
}
