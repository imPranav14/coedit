package io.github.impranav14.collab.document;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Cleanup for tests whose data really commits (not rolled back by a test transaction): tests over
 * HTTP, tests with several threads or transactions, restart tests. All test classes share one
 * database, and {@link DocumentRepositoryTests} checks that the documents table starts empty.
 *
 * <p>TRUNCATE, not DELETE. {@code document_ops} references itself (V2's self-FK), and nothing
 * indexes the referencing columns, so {@code DELETE FROM document_ops} checks every deleted row by
 * scanning the table: quadratic. Measured on 2026-12-05 (Entry 055): 5k ops 0.9 s, 10k 3.0 s,
 * 20k 11.9 s; 100k took minutes. TRUNCATE of both tables in one statement removes all rows at
 * once without row-by-row FK checks. Production never deletes ops (the log is append-only), so the
 * schema has no index for this; deleting documents or compacting logs would need one.
 */
public final class CommittedData {

	private CommittedData() {
	}

	public static void deleteAll(JdbcClient jdbc) {
		jdbc.sql("TRUNCATE document_ops, documents").update();
	}
}
