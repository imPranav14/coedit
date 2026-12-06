package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.ApplyResult;
import io.github.impranav14.collab.crdt.CrdtInternals;
import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.crdt.RgaDocument;
import io.github.impranav14.collab.document.SubmitResult.Committed;
import io.github.impranav14.collab.document.SubmitResult.Duplicate;
import io.github.impranav14.collab.document.SubmitResult.Rejected;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The submit protocol (DocumentEditor) against a real PostgreSQL 18.
 *
 * <p>Not {@code @Transactional}: the editor owns its transactions and refuses to run inside a
 * caller's (PROPAGATION_NEVER), and several tests need real commits. Every test cleans up.
 */
@IntegrationTest
class DocumentEditorTests {

	// The worked example from the Phase 4 plan.
	private static final Insert H = new Insert(new OpId(1, "alice"), OpId.HEAD, 'H');
	private static final Insert I = new Insert(new OpId(2, "alice"), H.id(), 'i');
	private static final Insert BANG = new Insert(new OpId(3, "bob"), I.id(), '!');            // Bob has seen "Hi"
	private static final Delete DELETE_I = new Delete(new OpId(3, "alice"), I.id());           // concurrent with BANG
	private static final Insert CAROL = new Insert(new OpId(10, "carol"), new OpId(9, "dave"), 'x'); // after a ghost
	private static final Insert DAVE = new Insert(new OpId(5, "dave"), BANG.id(), 'x');

	@Autowired
	private DocumentEditor editor;

	@Autowired
	private OpenDocuments openDocuments;

	@Autowired
	private OpLogRepository ops;

	@Autowired
	private DocumentRepository documents;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private TransactionTemplate tx;

	@Autowired
	private JdbcClient jdbc;

	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = documents.insert("editor test").id();
	}

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	@Test
	void theWorkedExampleFromThePlan() {
		assertThat(editor.submit(doc, H)).isEqualTo(new Committed(1));
		assertThat(editor.submit(doc, I)).isEqualTo(new Committed(2));
		assertThat(editor.submit(doc, BANG)).isEqualTo(new Committed(3));
		assertThat(editor.submit(doc, DELETE_I)).isEqualTo(new Committed(4));
		assertThat(editor.content(doc)).isEqualTo(new DocumentEditor.Content("H!", 4));

		// Bob's reply was lost and he resends: same seq back, nothing written, seq not consumed.
		assertThat(editor.submit(doc, BANG)).isEqualTo(new Duplicate(3));
		assertThat(ops.lastSeq(doc)).hasValue(4);

		// Carol refers to an element that doesn't exist: rejected before any transaction.
		assertThat(editor.submit(doc, CAROL))
			.isEqualTo(new Rejected(new ApplyResult.MissingDependency(new OpId(9, "dave"))));
		assertThat(ops.lastSeq(doc)).hasValue(4);

		// The next real op gets 5: neither the duplicate nor the rejection left a gap.
		assertThat(editor.submit(doc, DAVE)).isEqualTo(new Committed(5));
		assertThat(editor.content(doc)).isEqualTo(new DocumentEditor.Content("H!x", 5));
		assertThat(ops.readAll(doc)).extracting(StoredOp::op).containsExactly(H, I, BANG, DELETE_I, DAVE);
		assertMemoryEqualsReplayOfTheLog(doc);
	}

	@Test
	void anInsertReusingAnIdWithAnotherCharacterIsRejectedWithoutATransaction() {
		submitAll(H, I);
		var forged = new Insert(I.id(), H.id(), 'Q');

		SubmitResult result = editor.submit(doc, forged);

		assertThat(result).isInstanceOf(Rejected.class);
		assertThat(((Rejected) result).reason()).isInstanceOf(ApplyResult.Invalid.class);
		assertThat(ops.lastSeq(doc)).hasValue(2);
		assertThat(editor.content(doc).text()).isEqualTo("Hi");
	}

	@Test
	void aDeleteReusingAnInsertsIdIsCaughtByTheLog() {
		// Memory only remembers insert IDs, so check() says Applied (H exists, not deleted).
		// The lookup in the transaction finds (2,alice) as the insert of 'i' and refuses it (Q-019).
		submitAll(H, I);
		var forged = new Delete(I.id(), H.id());

		SubmitResult result = editor.submit(doc, forged);

		assertThat(result).isInstanceOf(Rejected.class);
		assertThat(((Rejected) result).reason()).isInstanceOf(ApplyResult.Invalid.class);
		assertThat(ops.lastSeq(doc)).as("the reserved seq was given back").hasValue(2);
		assertThat(editor.content(doc).text()).as("H was not deleted in memory").isEqualTo("Hi");
		assertMemoryEqualsReplayOfTheLog(doc);
	}

	@Test
	void aNewDeleteOfADeletedElementIsCommittedSoReplayMatchesMemory() {
		submitAll(H, I, DELETE_I);
		var bobAlsoDeletesI = new Delete(new OpId(7, "bob"), I.id());

		assertThat(editor.submit(doc, bobAlsoDeletesI)).isEqualTo(new Committed(4));
		assertThat(editor.submit(doc, bobAlsoDeletesI)).isEqualTo(new Duplicate(4));
		assertThat(editor.content(doc)).isEqualTo(new DocumentEditor.Content("H", 4));
		// The clock moved to 7 in memory; replay must reach the same clock (D-031).
		assertThat(replica(doc).clock()).isEqualTo(7);
		assertMemoryEqualsReplayOfTheLog(doc);
	}

	@Test
	void anUnknownDocumentIsRefusedWithoutCachingAnything() {
		int before = openDocuments.size();
		assertThatThrownBy(() -> editor.submit(UUID.randomUUID(), H)).isInstanceOf(DocumentNotFoundException.class);
		assertThat(openDocuments.size()).isEqualTo(before);
	}

	@Test
	void submitRefusesToRunInsideACallersTransaction() {
		// A joined transaction would commit later, with the caller's; memory would run ahead of the log.
		assertThatThrownBy(() -> tx.executeWithoutResult(status -> editor.submit(doc, H)))
			.isInstanceOf(IllegalTransactionStateException.class);
		assertThat(ops.lastSeq(doc)).hasValue(0);
	}

	/**
	 * The rollback test owed since Phase 2 (Entry 021). The database fails after the seq was
	 * reserved and before the op is stored: nothing may be left behind, in the log or in memory,
	 * and the next attempt gets the same seq.
	 */
	@Test
	void aFailureAfterReservingTheSeqLeavesNothingBehind() {
		var failing = new FailingAppendRepository(jdbc);
		var editorWithFailingDatabase = new DocumentEditor(failing, new OpenDocuments(failing), transactionManager, List.of());
		editorWithFailingDatabase.submit(doc, H);
		editorWithFailingDatabase.submit(doc, I);

		failing.failNextAppend = true;
		assertThatThrownBy(() -> editorWithFailingDatabase.submit(doc, BANG))
			.isInstanceOf(DataAccessResourceFailureException.class);

		assertThat(ops.lastSeq(doc)).as("seq bump rolled back").hasValue(2);
		assertThat(ops.findByOpId(doc, BANG.id())).as("no row").isEmpty();
		assertThat(editorWithFailingDatabase.content(doc)).as("memory untouched").isEqualTo(new DocumentEditor.Content("Hi", 2));

		// The client resends the same op: it gets the seq that failed, so there is no gap.
		assertThat(editorWithFailingDatabase.submit(doc, BANG)).isEqualTo(new Committed(3));
		assertThat(editorWithFailingDatabase.content(doc)).isEqualTo(new DocumentEditor.Content("Hi!", 3));
	}

	/**
	 * What the per-document Java lock is for, shown deterministically. Alice types "i" then "!"
	 * quickly; her client sends both without waiting (pipelining), and the server may handle them on
	 * two threads. "!" depends on "i", so it must be checked only after "i" is committed and applied.
	 * The first submit is held inside its transaction; the second thread must then be BLOCKED on the
	 * document's monitor (a thread state, so no timing is involved), and once released it commits.
	 * Without the lock, "!" would be checked at once and rejected as a missing dependency.
	 *
	 * <p>(The concurrent-submit test above cannot show this: its users never depend on each
	 * other's in-flight ops, and the database row lock alone already keeps its seqs gapless.)
	 */
	@Test
	void aPipelinedOpWaitsForTheOneBeforeItInsteadOfBeingRejected() throws Exception {
		var holding = new HoldingAppendRepository(jdbc);
		var lockedEditor = new DocumentEditor(holding, new OpenDocuments(holding), transactionManager, List.of());
		assertThat(lockedEditor.submit(doc, H)).isEqualTo(new Committed(1));

		holding.holdNextAppend = true;
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<SubmitResult> first = pool.submit(() -> lockedEditor.submit(doc, I));
			assertThat(holding.appendEntered.await(10, TimeUnit.SECONDS)).as("first submit is inside its transaction").isTrue();

			var secondThread = new Thread[1];
			Future<SubmitResult> second = pool.submit(() -> {
				secondThread[0] = Thread.currentThread();
				return lockedEditor.submit(doc, BANG);
			});
			// Wait for whichever happens: the second submit blocks on the lock, or it finishes.
			for (int attempt = 0; attempt < 1000 && !second.isDone()
				&& (secondThread[0] == null || secondThread[0].getState() != Thread.State.BLOCKED); attempt++) {
				Thread.sleep(10);
			}
			assertThat(second.isDone()).as("the second submit must wait, not finish (or be rejected) early").isFalse();
			assertThat(secondThread[0].getState()).isEqualTo(Thread.State.BLOCKED);

			holding.release.countDown();
			assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(new Committed(2));
			assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(new Committed(3));
		} finally {
			holding.release.countDown();
			pool.shutdownNow();
		}
		assertThat(lockedEditor.content(doc)).isEqualTo(new DocumentEditor.Content("Hi!", 3));
	}

	/**
	 * "Committed, but the reply never arrived": the instance restarts (simulated with a fresh
	 * OpenDocuments, so memory is empty) and the client resends. The new instance rebuilds the
	 * document from the log and recognises the op. Full-application restarts come in increment 5.
	 */
	@Test
	void aResendAfterARestartIsRecognisedFromTheLog() {
		submitAll(H, I);
		var afterRestart = new DocumentEditor(ops, new OpenDocuments(ops), transactionManager, List.of());

		assertThat(afterRestart.submit(doc, I)).isEqualTo(new Duplicate(2));
		assertThat(afterRestart.content(doc)).isEqualTo(new DocumentEditor.Content("Hi", 2));
	}

	/**
	 * Eight users submit 50 ops each to one document at the same time. Each user's ops depend only
	 * on that user's earlier ops, so every op is valid in any interleaving and must be committed.
	 * Seqs must come out as exactly 1..400 (no gap, no duplicate), and the in-memory replica must
	 * equal a replay of the log, element by element.
	 */
	@Test
	void concurrentSubmitsGetGaplessSeqsAndMemoryMatchesTheLog() throws Exception {
		int users = 8;
		int opsEach = 50;
		List<List<Operation>> perUser = new ArrayList<>();
		for (int u = 0; u < users; u++) {
			perUser.add(typingSession("user" + u, opsEach, new Random(u)));
		}

		// All users meet before each submit, so every round has one op from each user racing for
		// the document lock. That guarantees interleaving structurally (see the guard below); the
		// first version relied on the scheduler and failed its guard once (Entry 068).
		var round = new CyclicBarrier(users);
		ExecutorService pool = Executors.newFixedThreadPool(users);
		try {
			List<Future<List<SubmitResult>>> futures = new ArrayList<>();
			for (List<Operation> session : perUser) {
				futures.add(pool.submit(() -> {
					List<SubmitResult> results = new ArrayList<>();
					for (Operation op : session) {
						round.await(30, TimeUnit.SECONDS);
						results.add(editor.submit(doc, op));
					}
					return results;
				}));
			}

			List<Long> seqs = new ArrayList<>();
			int[] userAtSeq = new int[users * opsEach + 1];
			for (int u = 0; u < users; u++) {
				List<Long> mine = new ArrayList<>();
				for (SubmitResult result : futures.get(u).get(60, TimeUnit.SECONDS)) {
					assertThat(result).isInstanceOf(Committed.class);
					long seq = ((Committed) result).seq();
					mine.add(seq);
					userAtSeq[(int) seq] = u;
				}
				assertThat(mine).as("one user's ops commit in the order they were sent").isSorted();
				seqs.addAll(mine);
			}
			Collections.sort(seqs);
			assertThat(seqs).containsExactlyElementsOf(LongStream.rangeClosed(1, users * opsEach).boxed().toList());

			// Guard against a vacuous pass: the users really interleaved. Each round commits one op
			// per user (a user's next op waits for the next round), so within each round of
			// `users` consecutive seqs the user changes at least users - 1 times. Run back to back
			// instead, it would change only users - 1 times in total.
			int switches = 0;
			for (int s = 2; s <= users * opsEach; s++) {
				switches += userAtSeq[s] != userAtSeq[s - 1] ? 1 : 0;
			}
			assertThat(switches).as("times the submitting user changed along seq order")
				.isGreaterThanOrEqualTo((users - 1) * opsEach);
			System.out.printf("DocumentEditorTests: %d submits, the user changed %d times along seq order%n",
				users * opsEach, switches);
		} finally {
			pool.shutdownNow();
		}

		assertThat(ops.lastSeq(doc)).hasValue(users * opsEach);
		assertMemoryEqualsReplayOfTheLog(doc);
	}

	// --- helpers --------------------------------------------------------------------------------

	private void submitAll(Operation... toSubmit) {
		for (Operation op : toSubmit) {
			assertThat(editor.submit(doc, op)).as("submitting %s", op).isInstanceOf(Committed.class);
		}
	}

	/** One user's edits: typing in bursts, with some deletes, all made on the user's own replica. */
	private static List<Operation> typingSession(String user, int count, Random random) {
		var replica = new LocalReplica(user);
		List<Operation> session = new ArrayList<>();
		while (session.size() < count) {
			if (replica.visibleLength() > 0 && random.nextInt(4) == 0) {
				session.add(replica.delete(random.nextInt(replica.visibleLength())));
			} else {
				int codePoint = "abc 😀".codePointAt(random.nextInt(4) == 3 ? 4 : random.nextInt(4));
				session.add(replica.insert(random.nextInt(replica.visibleLength() + 1), codePoint));
			}
		}
		return session;
	}

	private RgaDocument replica(UUID documentId) {
		OpenDocuments.Holder holder = openDocuments.holder(documentId);
		synchronized (holder) {
			return holder.replica;
		}
	}

	/** P4: the cached replica equals a fresh replay of the committed log, tombstones and clock included. */
	private void assertMemoryEqualsReplayOfTheLog(UUID documentId) {
		var replayed = new RgaDocument();
		for (StoredOp entry : ops.readAll(documentId)) {
			assertThat(replayed.apply(entry.op()))
				.isInstanceOfAny(ApplyResult.Applied.class, ApplyResult.AlreadyDeleted.class);
		}
		RgaDocument live = replica(documentId);
		assertThat(CrdtInternals.elements(live)).isEqualTo(CrdtInternals.elements(replayed));
		assertThat(live.clock()).isEqualTo(replayed.clock());
		assertThat(live.text()).isEqualTo(replayed.text());
	}

	/** A repository whose next append waits until released, holding its transaction (and locks) open. */
	static final class HoldingAppendRepository extends OpLogRepository {
		volatile boolean holdNextAppend;
		final CountDownLatch appendEntered = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);

		HoldingAppendRepository(JdbcClient jdbc) {
			super(jdbc);
		}

		@Override
		void append(UUID documentId, long seq, Operation op) {
			if (holdNextAppend) {
				holdNextAppend = false;
				appendEntered.countDown();
				try {
					if (!release.await(30, TimeUnit.SECONDS)) {
						throw new IllegalStateException("test never released the held append");
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
			}
			super.append(documentId, seq, op);
		}
	}

	/** A repository whose append can be told to fail once, as if the database died mid-transaction. */
	static final class FailingAppendRepository extends OpLogRepository {
		volatile boolean failNextAppend;

		FailingAppendRepository(JdbcClient jdbc) {
			super(jdbc);
		}

		@Override
		void append(UUID documentId, long seq, Operation op) {
			if (failNextAppend) {
				failNextAppend = false;
				throw new DataAccessResourceFailureException("injected failure after the seq was reserved");
			}
			super.append(documentId, seq, op);
		}
	}
}
