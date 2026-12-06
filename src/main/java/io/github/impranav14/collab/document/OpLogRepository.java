package io.github.impranav14.collab.document;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * All SQL for a document's operation log ({@code document_ops}) and its commit counter
 * ({@code documents.last_seq}), and nothing else: no validation, no transactions, no decisions.
 * The caller (increment 4) runs these inside one transaction and decides what each result means.
 *
 * <p>Row format (D-028): an op's ID is {@code (lamport, replica_id)}; the element it refers to is
 * {@code (ref_lamport, ref_replica_id)}, with two NULLs meaning HEAD.
 *
 * <p>Thread safety: one shared instance; safe because its only field is the thread-safe
 * {@link JdbcClient}, and each call borrows its own connection (or joins the caller's transaction).
 */
@Repository
class OpLogRepository {

	private static final String COLUMNS =
		"seq, lamport, replica_id, op_type, ref_lamport, ref_replica_id, code_point, committed_at";

	private final JdbcClient jdbc;

	OpLogRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Reserves the document's next seq: {@code last_seq + 1}.
	 *
	 * <p>The UPDATE <b>locks the document's row until the surrounding transaction ends</b>. Any other
	 * transaction calling this for the same document waits here until then. So seqs are handed out
	 * one at a time and commit in order, and a rollback gives the number back (D-029). Outside a
	 * transaction it auto-commits at once, which is only useful in tests.
	 *
	 * @return the reserved seq, or empty if there is no such document
	 */
	OptionalLong nextSeq(UUID documentId) {
		return toOptionalLong(jdbc.sql("UPDATE documents SET last_seq = last_seq + 1 WHERE id = :id RETURNING last_seq")
			.param("id", documentId)
			.query(Long.class)
			.optional());
	}

	/** The seq of the document's last committed op (0 if none), or empty if there is no such document. */
	OptionalLong lastSeq(UUID documentId) {
		return toOptionalLong(jdbc.sql("SELECT last_seq FROM documents WHERE id = :id")
			.param("id", documentId)
			.query(Long.class)
			.optional());
	}

	/** The committed op with this ID in this document, if any: how a resent op is recognised (D-031). */
	Optional<StoredOp> findByOpId(UUID documentId, OpId opId) {
		return jdbc.sql("SELECT " + COLUMNS + " FROM document_ops"
				+ " WHERE document_id = :doc AND lamport = :lamport AND replica_id = :replica")
			.param("doc", documentId)
			.param("lamport", opId.lamport())
			.param("replica", opId.replicaId())
			.query(OpLogRepository::mapRow)
			.optional();
	}

	/**
	 * Appends one op at {@code seq}. The database's constraints are the backstop: a reused op ID
	 * throws {@link org.springframework.dao.DuplicateKeyException}; a parent or target that isn't
	 * committed, or any malformed value, throws another
	 * {@link org.springframework.dao.DataIntegrityViolationException}.
	 */
	void append(UUID documentId, long seq, Operation op) {
		OpId ref = switch (op) {
			case Insert insert -> insert.after();
			case Delete delete -> delete.target();
		};
		Integer codePoint = op instanceof Insert insert ? insert.codePoint() : null;
		jdbc.sql("INSERT INTO document_ops (document_id, seq, lamport, replica_id, op_type, ref_lamport,"
				+ " ref_replica_id, code_point) VALUES (:doc, :seq, :lamport, :replica, :type, :refLamport,"
				+ " :refReplica, :codePoint)")
			.param("doc", documentId)
			.param("seq", seq)
			.param("lamport", op.id().lamport())
			.param("replica", op.id().replicaId())
			.param("type", op instanceof Insert ? "insert" : "delete")
			// HEAD is stored as two NULLs; typed so PostgreSQL gets NULLs of the right type.
			.param("refLamport", ref.isHead() ? null : ref.lamport(), Types.BIGINT)
			.param("refReplica", ref.isHead() ? null : ref.replicaId(), Types.VARCHAR)
			.param("codePoint", codePoint, Types.INTEGER)
			.update();
	}

	/**
	 * Every op of the document in seq order: the replay order.
	 *
	 * <p>Loads the whole log into a list. For 100k ops that is tens of MB, briefly; streaming
	 * would avoid it but must keep a connection and transaction open while the caller works.
	 * Kept simple until increment 5 measures replay (D-035).
	 */
	/**
	 * Up to {@code limit} ops with {@code seq > afterSeq}, in seq order: one page of catch-up
	 * (D-042). Uses the primary key {@code (document_id, seq)}, so it costs the page, not the log.
	 */
	List<StoredOp> readAfter(UUID documentId, long afterSeq, int limit) {
		return jdbc.sql("SELECT " + COLUMNS + " FROM document_ops"
				+ " WHERE document_id = :doc AND seq > :afterSeq ORDER BY seq LIMIT :limit")
			.param("doc", documentId)
			.param("afterSeq", afterSeq)
			.param("limit", limit)
			.query(OpLogRepository::mapRow)
			.list();
	}

	List<StoredOp> readAll(UUID documentId) {
		return jdbc.sql("SELECT " + COLUMNS + " FROM document_ops WHERE document_id = :doc ORDER BY seq")
			.param("doc", documentId)
			.query(OpLogRepository::mapRow)
			.list();
	}

	/**
	 * One row to one StoredOp. The op is rebuilt through the CRDT constructors, so a row that the
	 * database's CHECKs somehow let through but Java rejects fails loudly here
	 * (IllegalArgumentException) instead of becoming part of a replica.
	 */
	private static StoredOp mapRow(ResultSet rs, int rowNum) throws SQLException {
		OpId id = new OpId(rs.getLong("lamport"), rs.getString("replica_id"));
		Long refLamport = rs.getObject("ref_lamport", Long.class);
		OpId ref = refLamport == null ? OpId.HEAD : new OpId(refLamport, rs.getString("ref_replica_id"));
		String type = rs.getString("op_type");
		Operation op = switch (type) {
			case "insert" -> new Insert(id, ref, rs.getInt("code_point"));
			case "delete" -> new Delete(id, ref);
			default -> throw new IllegalStateException("unknown op_type '" + type + "' at seq " + rs.getLong("seq"));
		};
		return new StoredOp(rs.getLong("seq"), op, rs.getObject("committed_at", OffsetDateTime.class).toInstant());
	}

	private static OptionalLong toOptionalLong(Optional<Long> value) {
		return value.map(OptionalLong::of).orElseGet(OptionalLong::empty);
	}
}
