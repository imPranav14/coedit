package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.stream.Stream;

import io.github.impranav14.collab.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/**
 * Checks what migration V2 created (the operation log), with raw SQL against a real PostgreSQL 18.
 * These are the database's own rules, which must hold even if a Java bug lets a bad op through.
 *
 * <p>Each test runs in a transaction that is rolled back afterwards (see {@link DocumentsSchemaTests}).
 * A failed statement aborts PostgreSQL's transaction, so a rejection is always a test's last statement.
 *
 * <p>Every rejection names the exact constraint. PostgreSQL evaluates CHECK constraints in
 * alphabetical order of name, so each bad row breaks one rule only; otherwise a test could pass
 * because a different rule fired.
 */
@IntegrationTest
@Transactional
class DocumentOpsSchemaTests {

	private static final long MAX_LAMPORT = 9_007_199_254_740_991L; // 2^53 - 1

	@Autowired
	private JdbcClient jdbc;

	/** A document whose log holds one op: (1,a) inserts 'H' at the start, at seq 1. */
	private UUID doc;

	@BeforeEach
	void documentWithOneOp() {
		doc = newDocument();
		insertOp(doc, Row.insert(1, 1, "a", null, null, 'H'));
	}

	@Test
	void flywayAppliedMigrationV2() {
		Boolean success = jdbc.sql("SELECT success FROM flyway_schema_history WHERE version = '2'")
			.query(Boolean.class)
			.single();
		assertThat(success).isTrue();
	}

	@Test
	void newDocumentsStartWithLastSeqZero() {
		long lastSeq = jdbc.sql("SELECT last_seq FROM documents WHERE id = :id").param("id", newDocument())
			.query(Long.class).single();
		assertThat(lastSeq).isZero();
	}

	@Test
	void negativeLastSeqIsRejected() {
		assertThatThrownBy(() -> jdbc.sql("UPDATE documents SET last_seq = -1 WHERE id = :id").param("id", doc).update())
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("documents_last_seq_nonneg");
	}

	@Test
	void validOpsAreStoredWithACommitTime() {
		insertOp(doc, Row.insert(2, 2, "a", 1L, "a", 'i'));     // after H
		insertOp(doc, Row.delete(3, 3, "b", 2L, "a"));          // b deletes i
		insertOp(doc, Row.insert(4, 3, "c", 2L, "a", '!'));     // after the deleted i: allowed

		var stored = jdbc.sql("SELECT seq, op_type, code_point, committed_at FROM document_ops"
				+ " WHERE document_id = :doc ORDER BY seq")
			.param("doc", doc)
			.query((rs, n) -> new Object[] {rs.getLong("seq"), rs.getString("op_type"),
				rs.getObject("code_point", Integer.class), rs.getObject("committed_at", OffsetDateTime.class)})
			.list();
		assertThat(stored).extracting(r -> r[0]).containsExactly(1L, 2L, 3L, 4L);
		assertThat(stored).extracting(r -> r[1]).containsExactly("insert", "insert", "delete", "insert");
		assertThat(stored).extracting(r -> r[2]).containsExactly((int) 'H', (int) 'i', null, (int) '!');
		assertThat(stored).allSatisfy(r -> assertThat(r[3]).isNotNull());
	}

	@Test
	void boundaryValuesAreAccepted() {
		insertOp(doc, Row.insert(2, MAX_LAMPORT, "a", null, null, 'z'));      // largest Lamport value
		insertOp(doc, Row.insert(3, 2, "x".repeat(64), 1L, "a", 0));          // 64-char replica ID, code point 0
		insertOp(doc, Row.insert(4, 3, "A-Z_0-9", 1L, "a", 0xD7FF));          // just below the surrogates
		insertOp(doc, Row.insert(5, 4, "a", 1L, "a", 0xE000));                // just above them
		insertOp(doc, Row.insert(6, 5, "a", 1L, "a", 0x10FFFF));              // last code point
		insertOp(doc, Row.insert(7, 6, "a", 1L, "a", "😀".codePointAt(0)));   // outside the BMP
		assertThat(countOps(doc)).isEqualTo(7);
	}

	// --- one broken rule per row ------------------------------------------------------------

	static Stream<Arguments> rowsThatBreakOneRule() {
		return Stream.of(
			Arguments.of("seq 0", Row.insert(0, 2, "a", 1L, "a", 'x'), "document_ops_seq_positive"),
			Arguments.of("lamport 0", Row.insert(2, 0, "b", null, null, 'x'), "document_ops_lamport_range"),
			Arguments.of("lamport 2^53", Row.insert(2, MAX_LAMPORT + 1, "b", null, null, 'x'), "document_ops_lamport_range"),
			Arguments.of("replica ID with a space", Row.insert(2, 2, "a b", 1L, "a", 'x'), "document_ops_replica_id_format"),
			Arguments.of("empty replica ID", Row.insert(2, 2, "", 1L, "a", 'x'), "document_ops_replica_id_format"),
			Arguments.of("65-char replica ID", Row.insert(2, 2, "x".repeat(65), 1L, "a", 'x'), "document_ops_replica_id_format"),
			Arguments.of("non-ASCII replica ID", Row.insert(2, 2, "ünï", 1L, "a", 'x'), "document_ops_replica_id_format"),
			Arguments.of("unknown op type", new Row(2, 2, "a", "update", 1L, "a", null), "document_ops_op_type_valid"),
			Arguments.of("half a reference", Row.insert(2, 2, "a", 1L, null, 'x'), "document_ops_ref_complete"),
			Arguments.of("insert not newer than its parent", Row.insert(2, 1, "b", 1L, "a", 'x'), "document_ops_newer_than_ref"),
			Arguments.of("delete not newer than its target", Row.delete(2, 1, "b", 1L, "a"), "document_ops_newer_than_ref"),
			Arguments.of("delete of HEAD", Row.delete(2, 2, "b", null, null), "document_ops_delete_shape"),
			Arguments.of("delete carrying a character", new Row(2, 2, "b", "delete", 1L, "a", (int) 'x'), "document_ops_delete_shape"),
			Arguments.of("insert without a character", new Row(2, 2, "a", "insert", 1L, "a", null), "document_ops_insert_shape"),
			Arguments.of("insert of a lone surrogate", Row.insert(2, 2, "a", 1L, "a", 0xD800), "document_ops_insert_shape"),
			Arguments.of("insert above U+10FFFF", Row.insert(2, 2, "a", 1L, "a", 0x110000), "document_ops_insert_shape"),
			Arguments.of("negative code point", Row.insert(2, 2, "a", 1L, "a", -1), "document_ops_insert_shape"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rowsThatBreakOneRule")
	void rowBreakingOneRuleIsRejectedByThatRule(String name, Row row, String constraint) {
		assertThatThrownBy(() -> insertOp(doc, row))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraint);
	}

	// --- keys --------------------------------------------------------------------------------

	@Test
	void anOpIdIsStoredAtMostOncePerDocument() {
		// The same op resent and given a new seq: the unique key refuses the second copy (D-031).
		assertThatThrownBy(() -> insertOp(doc, Row.insert(2, 1, "a", null, null, 'H')))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_op_id_unique");
	}

	@Test
	void aDeleteCannotReuseAnInsertsId() {
		// The case the engine alone cannot see (Q-019): uniqueness covers all op types.
		insertOp(doc, Row.insert(2, 2, "a", 1L, "a", 'i'));
		// (2,a) is taken by the insert of 'i'; a delete claiming (2,a) is refused.
		assertThatThrownBy(() -> insertOp(doc, Row.delete(3, 2, "a", 1L, "a")))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_op_id_unique");
	}

	@Test
	void theSameOpIdMayExistInDifferentDocuments() {
		UUID other = newDocument();
		insertOp(other, Row.insert(1, 1, "a", null, null, 'H')); // same ID as in `doc`, separate log
		assertThat(countOps(other)).isEqualTo(1);
	}

	@Test
	void aSeqIsUsedAtMostOncePerDocument() {
		assertThatThrownBy(() -> insertOp(doc, Row.insert(1, 2, "a", 1L, "a", 'x')))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_pkey");
	}

	@Test
	void anInsertAfterAnOpThatWasNeverCommittedIsRejected() {
		assertThatThrownBy(() -> insertOp(doc, Row.insert(2, 10, "b", 9L, "dave", 'x')))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_ref_fk");
	}

	@Test
	void aDeleteOfAnOpThatWasNeverCommittedIsRejected() {
		assertThatThrownBy(() -> insertOp(doc, Row.delete(2, 10, "b", 9L, "dave")))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_ref_fk");
	}

	@Test
	void anOpCannotReferToAnotherDocumentsOps() {
		UUID other = newDocument();
		// (1,a) exists, but in `doc`, not in `other`: the reference includes the document ID.
		assertThatThrownBy(() -> insertOp(other, Row.insert(1, 2, "a", 1L, "a", 'x')))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_ref_fk");
	}

	@Test
	void opsNeedAnExistingDocument() {
		assertThatThrownBy(() -> insertOp(UUID.randomUUID(), Row.insert(1, 1, "a", null, null, 'x')))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("document_ops_document_fk");
	}

	@Test
	void knownLimitTheDatabaseAcceptsADeleteWhoseTargetIsADelete() {
		// D-032's documented limit: the foreign key sees an op ID, not whether it was an insert.
		// The engine rejects such an op before it gets here (MissingDependency: no such element).
		insertOp(doc, Row.delete(2, 2, "b", 1L, "a"));
		insertOp(doc, Row.delete(3, 3, "c", 2L, "b")); // targets the delete (2,b)
		assertThat(countOps(doc)).isEqualTo(3);
	}

	// --- helpers -----------------------------------------------------------------------------

	/** One row of document_ops, minus document_id and committed_at. */
	record Row(long seq, long lamport, String replicaId, String opType, Long refLamport, String refReplicaId,
		Integer codePoint) {

		static Row insert(long seq, long lamport, String replicaId, Long refLamport, String refReplicaId, int codePoint) {
			return new Row(seq, lamport, replicaId, "insert", refLamport, refReplicaId, codePoint);
		}

		static Row delete(long seq, long lamport, String replicaId, Long refLamport, String refReplicaId) {
			return new Row(seq, lamport, replicaId, "delete", refLamport, refReplicaId, null);
		}
	}

	private UUID newDocument() {
		return jdbc.sql("INSERT INTO documents (title) VALUES ('ops test') RETURNING id").query(UUID.class).single();
	}

	/** Typed parameters, so NULLs reach PostgreSQL as NULLs of the right type. */
	private void insertOp(UUID document, Row r) {
		jdbc.sql("INSERT INTO document_ops (document_id, seq, lamport, replica_id, op_type, ref_lamport,"
				+ " ref_replica_id, code_point) VALUES (:doc, :seq, :lamport, :replica, :type, :refLamport,"
				+ " :refReplica, :codePoint)")
			.param("doc", document)
			.param("seq", r.seq())
			.param("lamport", r.lamport())
			.param("replica", r.replicaId())
			.param("type", r.opType())
			.param("refLamport", r.refLamport(), Types.BIGINT)
			.param("refReplica", r.refReplicaId(), Types.VARCHAR)
			.param("codePoint", r.codePoint(), Types.INTEGER)
			.update();
	}

	private long countOps(UUID document) {
		return jdbc.sql("SELECT count(*) FROM document_ops WHERE document_id = :doc").param("doc", document)
			.query(Long.class).single();
	}
}
