package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.UUID;

import io.github.impranav14.collab.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/**
 * Checks what migration V1 created, using raw SQL against a real PostgreSQL 18.
 * No application code is involved: these tests pin down the database's own rules,
 * which must hold even if a bug lets bad data past the Java validation.
 *
 * <p>{@code @Transactional} on a test class means: each test runs in a transaction that
 * Spring rolls back afterwards, so inserted rows never leak into other tests. This works
 * only because the SQL runs on the test's own thread (see journal Entry 017).
 */
@IntegrationTest
@Transactional
class DocumentsSchemaTests {

	private static final String INSERT_RETURNING =
		"INSERT INTO documents (title) VALUES (:title) RETURNING id, version, created_at, updated_at";

	@Autowired
	private JdbcClient jdbc;

	@Test
	void flywayAppliedMigrationV1() {
		Boolean success = jdbc.sql("SELECT success FROM flyway_schema_history WHERE version = '1'")
			.query(Boolean.class)
			.single();

		assertThat(success).isTrue();
	}

	@Test
	void insertFillsInDatabaseDefaults() {
		Row row = jdbc.sql(INSERT_RETURNING)
			.param("title", "Design notes")
			.query(Row.class)
			.single();

		assertThat(row.id().version()).as("uuidv7() default").isEqualTo(7);
		assertThat(row.version()).isZero();
		assertThat(row.createdAt()).isNotNull();
		// now() is the transaction's start time, so both defaults get the exact same value.
		assertThat(row.updatedAt()).isEqualTo(row.createdAt());
	}

	@Test
	void titleOfExactly200CharactersIsAccepted() {
		Row row = jdbc.sql(INSERT_RETURNING)
			.param("title", "a".repeat(200))
			.query(Row.class)
			.single();

		assertThat(row.id()).isNotNull();
	}

	@Test
	void titleOf201CharactersIsRejected() {
		assertThatThrownBy(() -> insert("a".repeat(201)))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("documents_title_max_len");
	}

	@Test
	void emptyTitleIsRejected() {
		assertThatThrownBy(() -> insert(""))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("documents_title_not_blank");
	}

	@Test
	void allSpacesTitleIsRejected() {
		assertThatThrownBy(() -> insert("   "))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("documents_title_not_blank");
	}

	@Test
	void nullTitleIsRejected() {
		assertThatThrownBy(() -> insert(null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("null value in column \"title\"");
	}

	@Test
	void negativeVersionIsRejected() {
		UUID id = jdbc.sql("INSERT INTO documents (title) VALUES ('x') RETURNING id")
			.query(UUID.class)
			.single();

		assertThatThrownBy(() -> jdbc.sql("UPDATE documents SET version = -1 WHERE id = :id")
				.param("id", id)
				.update())
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("documents_version_nonneg");
	}

	private void insert(String title) {
		jdbc.sql("INSERT INTO documents (title) VALUES (:title)").param("title", title).update();
	}

	/** The columns RETURNING gives back. JdbcClient maps snake_case columns to these components. */
	record Row(UUID id, long version, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
	}

}
