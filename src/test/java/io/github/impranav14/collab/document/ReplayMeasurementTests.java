package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.ApplyResult;
import io.github.impranav14.collab.crdt.RgaDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Measures how long it takes to rebuild a document from its log (D-035), to decide whether
 * snapshots are needed (Q-009). Records numbers; asserts only that the result is correct, never
 * how fast it was, because timings depend on the machine.
 *
 * <p>Run on demand: {@code ./mvnw test -Dtest=ReplayMeasurementTests -Dreplay.measure=true}.
 *
 * <p>The log is synthetic, written with SQL {@code generate_series}: one user typing forwards (a
 * chain of inserts, each after the previous character) with every fourth character later deleted.
 * 80% inserts, 20% deletes. That is the common shape; it is also RGA's cheapest case, since each
 * insert is the parent's newest child and the skip loop does no work. Many concurrent inserts at one
 * spot would cost more, and are not measured here.
 */
@IntegrationTest
@EnabledIfSystemProperty(named = "replay.measure", matches = "true")
class ReplayMeasurementTests {

	private static final int RUNS = 5;

	@Autowired
	private OpLogRepository ops;

	@Autowired
	private DocumentRepository documents;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private JdbcClient jdbc;

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	@Test
	void measureReplayOf10kAnd100kOps() {
		writeLog(documents.insert("warm-up").id(), 2_000);
		measure(10_000);
		measure(100_000);
	}

	private void measure(int totalOps) {
		UUID doc = documents.insert("replay " + totalOps).id();
		int inserts = writeLog(doc, totalOps);
		int deletes = totalOps - inserts;

		List<Long> readMs = new ArrayList<>();
		List<Long> applyMs = new ArrayList<>();
		List<Long> loadMs = new ArrayList<>();
		for (int run = 0; run < RUNS; run++) {
			long t0 = System.nanoTime();
			List<StoredOp> log = ops.readAll(doc);
			long t1 = System.nanoTime();
			var replica = new RgaDocument();
			for (StoredOp entry : log) {
				assertThat(replica.apply(entry.op())).isInstanceOf(ApplyResult.Applied.class);
			}
			long t2 = System.nanoTime();
			assertThat(replica.visibleLength()).isEqualTo(inserts - deletes);

			// The whole path a restarted server takes: fresh memory, one read-only transaction, checks.
			var restarted = new DocumentEditor(ops, new OpenDocuments(ops), transactionManager, List.of());
			long t3 = System.nanoTime();
			DocumentEditor.Content content = restarted.content(doc);
			long t4 = System.nanoTime();
			assertThat(content.lastSeq()).isEqualTo(totalOps);
			assertThat(content.text()).isEqualTo(replica.text());

			readMs.add((t1 - t0) / 1_000_000);
			applyMs.add((t2 - t1) / 1_000_000);
			loadMs.add((t4 - t3) / 1_000_000);
		}
		System.out.printf("REPLAY %,7d ops (%,d inserts, %,d deletes): read rows min %d / median %d ms;"
				+ " apply min %d / median %d ms; full load min %d / median %d ms (%d runs)%n",
			totalOps, inserts, deletes, min(readMs), median(readMs), min(applyMs), median(applyMs),
			min(loadMs), median(loadMs), RUNS);
	}

	/**
	 * Writes a valid log straight into the table: inserts 1..I form one chain; delete k (seq I + k)
	 * removes insert 4k. Every delete's Lamport value I + k exceeds its target's 4k because I = 0.8n
	 * and k is at most 0.2n. Returns the number of inserts.
	 */
	private int writeLog(UUID doc, int totalOps) {
		int inserts = totalOps * 4 / 5;
		int deletes = totalOps - inserts;
		jdbc.sql("""
				INSERT INTO document_ops (document_id, seq, lamport, replica_id, op_type, ref_lamport, ref_replica_id, code_point)
				SELECT :doc, g, g, 'r', 'insert', NULLIF(g - 1, 0), CASE WHEN g = 1 THEN NULL ELSE 'r' END, 97 + g % 26
				FROM generate_series(1, :inserts) AS g""")
			.param("doc", doc).param("inserts", inserts).update();
		jdbc.sql("""
				INSERT INTO document_ops (document_id, seq, lamport, replica_id, op_type, ref_lamport, ref_replica_id, code_point)
				SELECT :doc, :inserts + k, :inserts + k, 'r', 'delete', 4 * k, 'r', NULL
				FROM generate_series(1, :deletes) AS k""")
			.param("doc", doc).param("inserts", inserts).param("deletes", deletes).update();
		jdbc.sql("UPDATE documents SET last_seq = :total WHERE id = :doc").param("total", totalOps).param("doc", doc).update();
		return inserts;
	}

	private static long min(List<Long> values) {
		return Collections.min(values);
	}

	private static long median(List<Long> values) {
		List<Long> sorted = new ArrayList<>(values);
		Collections.sort(sorted);
		return sorted.get(sorted.size() / 2);
	}
}
