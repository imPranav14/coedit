package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * OpLogRepository against a real PostgreSQL 18.
 *
 * <p>Not {@code @Transactional}: two tests need two real transactions at the same time, which a
 * single rolled-back test transaction cannot give. Everything commits, so every test cleans up
 * ({@link CommittedData}), and each starts from an empty database.
 */
@IntegrationTest
class OpLogRepositoryTests {

	private static final Insert H = new Insert(new OpId(1, "alice"), OpId.HEAD, 'H');
	private static final Insert I = new Insert(new OpId(2, "alice"), H.id(), 'i');
	private static final Insert GRIN = new Insert(new OpId(3, "bob"), I.id(), "😀".codePointAt(0));
	private static final Delete DELETE_I = new Delete(new OpId(3, "alice"), I.id());

	@Autowired
	private OpLogRepository ops;

	@Autowired
	private DocumentRepository documents;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private TransactionTemplate tx;

	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = documents.insert("log test").id();
	}

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	// --- the seq counter -----------------------------------------------------------------------

	@Test
	void nextSeqHandsOutOneTwoThree() {
		assertThat(ops.lastSeq(doc)).hasValue(0);
		assertThat(ops.nextSeq(doc)).hasValue(1);
		assertThat(ops.nextSeq(doc)).hasValue(2);
		assertThat(ops.nextSeq(doc)).hasValue(3);
		assertThat(ops.lastSeq(doc)).hasValue(3);
	}

	@Test
	void unknownDocumentHasNoSeq() {
		UUID missing = UUID.randomUUID();
		assertThat(ops.nextSeq(missing)).isEmpty();
		assertThat(ops.lastSeq(missing)).isEmpty();
	}

	@Test
	void seqCountersAreIndependentPerDocument() {
		UUID other = documents.insert("other").id();
		ops.nextSeq(doc);
		ops.nextSeq(doc);
		assertThat(ops.nextSeq(other)).hasValue(1);
	}

	@Test
	void rollbackGivesTheSeqBack() {
		// The whole point of D-029: a failed submit must not leave a hole in the seqs.
		tx.executeWithoutResult(status -> {
			assertThat(ops.nextSeq(doc)).hasValue(1);
			ops.append(doc, 1, H);
			status.setRollbackOnly(); // as if the op failed after the seq was reserved
		});

		assertThat(ops.lastSeq(doc)).as("bump undone").hasValue(0);
		assertThat(ops.readAll(doc)).as("row undone").isEmpty();
		assertThat(ops.nextSeq(doc)).as("the same number is handed out again: no gap").hasValue(1);
	}

	/**
	 * The row lock behind D-029, shown without sleeps or timing. Transaction 1 reserves seq 1 and
	 * stays open. Transaction 2 tries to reserve with lock_timeout set: while the row is locked its
	 * UPDATE must fail with a lock error, however fast or slow the machine is. Once transaction 1
	 * commits, transaction 2's retry gets seq 2: the reservations were serialized, in commit order.
	 */
	@Test
	void nextSeqLocksTheDocumentRowUntilCommit() throws Exception {
		var reserved = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		CompletableFuture<OptionalLong> first = CompletableFuture.supplyAsync(() -> tx.execute(status -> {
			OptionalLong seq = ops.nextSeq(doc);
			reserved.countDown();
			await(release); // keep the transaction, and its row lock, open
			return seq;
		}));

		try {
			assertThat(reserved.await(10, TimeUnit.SECONDS)).as("transaction 1 reserved a seq").isTrue();
			// Asserts PostgreSQL's own answer, SQLSTATE 55P03 (lock_not_available), not a Spring
			// exception type: Spring 7 reports 55P03 as a generic UncategorizedSQLException, not as
			// PessimisticLockingFailureException (found when this test first ran; see journal).
			assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
				jdbc.sql("SET LOCAL lock_timeout = '200ms'").update();
				ops.nextSeq(doc);
			}))
				.as("the row is locked by transaction 1")
				.isInstanceOf(DataAccessException.class)
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo("55P03"));
		} finally {
			release.countDown();
		}

		OptionalLong firstSeq = first.get(10, TimeUnit.SECONDS);
		assertThat(firstSeq).hasValue(1);
		OptionalLong secondSeq = tx.execute(status -> ops.nextSeq(doc));
		assertThat(secondSeq).as("after transaction 1 committed").hasValue(2);
	}

	/**
	 * The same lock, but transaction 2 really waits instead of timing out. This is what catches a
	 * "read last_seq, then write it + 1" implementation: its read would not wait, would see 0, and
	 * after transaction 1 committed it would hand out 1 again (a lost update, duplicate seq).
	 * <ul>
	 * <li>Holder commits: the waiter must get 2.</li>
	 * <li>Holder rolls back: the waiter must get 1, the number given back. No gap under concurrency.</li>
	 * </ul>
	 * The test waits for a condition (PostgreSQL reports a backend waiting on a lock), never for time.
	 */
	@ParameterizedTest(name = "holder commits: {0}")
	@ValueSource(booleans = {true, false})
	void aWaitingReservationGetsTheRightNumberWhenTheHolderFinishes(boolean holderCommits) throws Exception {
		var reserved = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		CompletableFuture<OptionalLong> holder = CompletableFuture.supplyAsync(() -> tx.execute(status -> {
			OptionalLong seq = ops.nextSeq(doc);
			reserved.countDown();
			await(release);
			if (!holderCommits) {
				status.setRollbackOnly();
			}
			return seq;
		}));
		CompletableFuture<OptionalLong> waiter;
		try {
			assertThat(reserved.await(10, TimeUnit.SECONDS)).isTrue();
			waiter = CompletableFuture.supplyAsync(() -> tx.execute(status -> ops.nextSeq(doc)));
			awaitABackendWaitingForALock();
		} finally {
			release.countDown();
		}

		OptionalLong held = holder.get(10, TimeUnit.SECONDS);
		OptionalLong waited = waiter.get(10, TimeUnit.SECONDS);
		assertThat(held).hasValue(1);
		assertThat(waited).hasValue(holderCommits ? 2 : 1);
		assertThat(ops.lastSeq(doc)).hasValue(holderCommits ? 2 : 1);
	}

	// --- appending and reading the log ---------------------------------------------------------

	@Test
	void everyKindOfOpRoundTrips() {
		List<Operation> written = List.of(H, I, GRIN, DELETE_I);
		for (int k = 0; k < written.size(); k++) {
			ops.append(doc, k + 1, written.get(k));
		}

		List<StoredOp> read = ops.readAll(doc);
		assertThat(read).extracting(StoredOp::op).containsExactlyElementsOf(written); // records: equal by value
		assertThat(read).extracting(StoredOp::seq).containsExactly(1L, 2L, 3L, 4L);
		assertThat(read).allSatisfy(stored -> assertThat(stored.committedAt()).isNotNull());
		// HEAD went in as two NULLs and came back as HEAD.
		assertThat(((Insert) read.getFirst().op()).after()).isEqualTo(OpId.HEAD);
	}

	@Test
	void readAllIsInSeqOrderNotInsertionOrder() {
		var b = new Insert(new OpId(2, "bob"), OpId.HEAD, 'b');
		ops.append(doc, 2, b); // written first, at seq 2
		ops.append(doc, 1, H); // written second, at seq 1
		assertThat(ops.readAll(doc)).extracting(StoredOp::seq).containsExactly(1L, 2L);
	}

	@Test
	void emptyLogReadsAsEmpty() {
		assertThat(ops.readAll(doc)).isEmpty();
	}

	@Test
	void findByOpIdFindsInsertsAndDeletesWithTheirSeq() {
		ops.append(doc, 1, H);
		ops.append(doc, 2, I);
		ops.append(doc, 3, DELETE_I);

		assertThat(ops.findByOpId(doc, I.id())).hasValueSatisfying(stored -> {
			assertThat(stored.seq()).isEqualTo(2);
			assertThat(stored.op()).isEqualTo(I);
		});
		assertThat(ops.findByOpId(doc, DELETE_I.id())).map(StoredOp::seq).hasValue(3L);
		assertThat(ops.findByOpId(doc, new OpId(9, "dave"))).isEmpty();
	}

	@Test
	void findByOpIdLooksOnlyInTheGivenDocument() {
		UUID other = documents.insert("other").id();
		ops.append(other, 1, H);
		assertThat(ops.findByOpId(doc, H.id())).isEmpty();
	}

	@Test
	void appendingAnOpIdTwiceThrowsDuplicateKeyException() {
		// The backstop increment 4 relies on if a duplicate ever gets past the lookup.
		ops.append(doc, 1, H);
		assertThatThrownBy(() -> ops.append(doc, 2, H)).isInstanceOf(DuplicateKeyException.class);
	}

	/** Polls PostgreSQL until some session in this database is blocked on a lock (at most 10 s). */
	private void awaitABackendWaitingForALock() throws InterruptedException {
		for (int attempt = 0; attempt < 1000; attempt++) {
			long waiting = jdbc.sql("SELECT count(*) FROM pg_stat_activity"
					+ " WHERE datname = current_database() AND wait_event_type = 'Lock'")
				.query(Long.class).single();
			if (waiting > 0) {
				return;
			}
			Thread.sleep(10);
		}
		throw new AssertionError("transaction 2 never blocked on the document's row lock");
	}

	/** The SQLSTATE of the first SQLException in the cause chain, or null. */
	private static String sqlState(Throwable t) {
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof SQLException sql) {
				return sql.getSQLState();
			}
		}
		return null;
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("test never released transaction 1");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
