package io.github.impranav14.collab.document;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * All SQL for the {@code documents} table, and nothing else (D-015): no validation and no
 * transactions. The service decides what is valid and where a transaction begins and ends.
 * Called outside a transaction, each method runs as its own auto-committed statement.
 *
 * <p>Thread safety: Spring creates one instance shared by every request thread. That is safe
 * because the only field is the thread-safe {@link JdbcClient}; each call builds its own
 * statement and borrows its own connection from the pool.
 */
@Repository
class DocumentRepository {

	private static final String COLUMNS = "id, title, version, created_at, updated_at";

	private final JdbcClient jdbc;

	// Constructor injection: Spring sees the single constructor and passes the auto-configured
	// JdbcClient. No @Autowired needed when there is only one constructor.
	DocumentRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Inserts a document; the database fills in id, version and timestamps. */
	Document insert(String title) {
		return jdbc.sql("INSERT INTO documents (title) VALUES (:title) RETURNING " + COLUMNS)
			.param("title", title)
			.query(DocumentRepository::mapRow)
			.single();
	}

	Optional<Document> findById(UUID id) {
		return jdbc.sql("SELECT " + COLUMNS + " FROM documents WHERE id = :id")
			.param("id", id)
			.query(DocumentRepository::mapRow)
			.optional();
	}

	/**
	 * Newest first. {@code id} breaks ties between rows with the same {@code created_at}
	 * (rows created in one transaction share it), so the order is always fully defined.
	 */
	List<Document> findNewest(int limit) {
		return jdbc.sql("SELECT " + COLUMNS + " FROM documents"
				+ " ORDER BY created_at DESC, id DESC LIMIT :limit")
			.param("limit", limit)
			.query(DocumentRepository::mapRow)
			.list();
	}

	/**
	 * Renames only if the row still has {@code expectedVersion}. The check and the write are
	 * one statement, so no other transaction can change the row between them.
	 *
	 * @return the updated row, or empty if no row matched: either the id doesn't exist or the
	 *         version is stale. Telling those apart is the caller's job.
	 */
	Optional<Document> updateTitle(UUID id, String title, long expectedVersion) {
		return jdbc.sql("UPDATE documents"
				+ " SET title = :title, version = version + 1, updated_at = now()"
				+ " WHERE id = :id AND version = :expectedVersion"
				+ " RETURNING " + COLUMNS)
			.param("id", id)
			.param("title", title)
			.param("expectedVersion", expectedVersion)
			.query(DocumentRepository::mapRow)
			.optional();
	}

	/**
	 * One row to one Document. Its signature matches Spring's {@link org.springframework.jdbc.core.RowMapper} interface, so
	 * {@code DocumentRepository::mapRow} can be passed wherever a RowMapper is expected. pgjdbc returns timestamptz as OffsetDateTime (always in UTC);
	 * toInstant() drops the offset, which carries no information here.
	 */
	private static Document mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new Document(
			rs.getObject("id", UUID.class),
			rs.getString("title"),
			rs.getLong("version"),
			rs.getObject("created_at", OffsetDateTime.class).toInstant(),
			rs.getObject("updated_at", OffsetDateTime.class).toInstant());
	}

}
