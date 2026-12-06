package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.document.SubmitResult.Committed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The {@link CommitListener} contract (D-043): told once per newly committed op, after COMMIT and
 * after the in-memory apply, under the document's lock (so in seq order), and a listener's failure
 * harms nothing. Each test builds its own editor with its own listeners on the real database.
 */
@IntegrationTest
class CommitListenerTests {

	private static final Insert H = new Insert(new OpId(1, "alice"), OpId.HEAD, 'H');
	private static final Insert I = new Insert(new OpId(2, "alice"), H.id(), 'i');
	private static final Insert BANG = new Insert(new OpId(3, "bob"), I.id(), '!');
	private static final Delete DELETE_I = new Delete(new OpId(3, "alice"), I.id());
	private static final Insert CAROL = new Insert(new OpId(10, "carol"), new OpId(9, "dave"), 'x');

	@Autowired
	private OpLogRepository ops;

	@Autowired
	private DocumentRepository documents;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private JdbcClient jdbc;

	private UUID doc;

	@BeforeEach
	void newDocument() {
		doc = documents.insert("listener test").id();
	}

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	record Heard(long seq, Operation op) {
	}

	@Test
	void listenersHearEachNewCommitOnceAndNothingElse() {
		List<Heard> heard = new ArrayList<>();
		DocumentEditor editor = editor(ops, (documentId, seq, op) -> heard.add(new Heard(seq, op)));

		editor.submit(doc, H);
		editor.submit(doc, I);
		editor.submit(doc, BANG);
		editor.submit(doc, BANG);      // duplicate: not announced
		editor.submit(doc, CAROL);     // rejected (missing dependency): not announced
		editor.submit(doc, DELETE_I);

		assertThat(heard).containsExactly(new Heard(1, H), new Heard(2, I), new Heard(3, BANG), new Heard(4, DELETE_I));
	}

	@Test
	void aListenerRunsAfterCommitAfterTheMemoryUpdateAndUnderTheDocumentLock() {
		var observations = new ArrayList<String>();
		OpenDocuments openDocuments = new OpenDocuments(ops);
		DocumentEditor[] self = new DocumentEditor[1];
		self[0] = new DocumentEditor(ops, openDocuments, transactionManager, List.of((documentId, seq, op) -> {
			// Durable: a separate connection, outside any transaction, can already read the row.
			observations.add("row visible: " + ops.findByOpId(documentId, op.id()).isPresent());
			// Applied: the editor's own view already includes it (the lock is reentrant).
			observations.add("content: " + self[0].content(documentId));
			// Under the lock: the thread holds the document's monitor.
			observations.add("holds lock: " + Thread.holdsLock(openDocuments.holder(documentId)));
		}));

		assertThat(self[0].submit(doc, H)).isEqualTo(new Committed(1));

		assertThat(observations).containsExactly(
			"row visible: true",
			"content: " + new DocumentEditor.Content("H", 1),
			"holds lock: true");
	}

	@Test
	void aFailingListenerNeitherFailsTheSubmitNorSilencesTheOthers() {
		List<Heard> heard = new ArrayList<>();
		DocumentEditor editor = editor(ops,
			(documentId, seq, op) -> {
				throw new IllegalStateException("broadcast failed");
			},
			(documentId, seq, op) -> heard.add(new Heard(seq, op)));

		assertThat(editor.submit(doc, H)).as("the op is committed regardless").isEqualTo(new Committed(1));
		assertThat(heard).as("the next listener still heard it").containsExactly(new Heard(1, H));
		assertThat(editor.content(doc)).isEqualTo(new DocumentEditor.Content("H", 1));
	}

	@Test
	void nothingIsAnnouncedWhenTheTransactionFails() {
		List<Heard> heard = new ArrayList<>();
		var failing = new DocumentEditorTests.FailingAppendRepository(jdbc);
		DocumentEditor editor = editor(failing, (documentId, seq, op) -> heard.add(new Heard(seq, op)));
		editor.submit(doc, H);

		failing.failNextAppend = true;
		assertThatThrownBy(() -> editor.submit(doc, I)).isInstanceOf(DataAccessResourceFailureException.class);

		assertThat(heard).containsExactly(new Heard(1, H));
	}

	/**
	 * What the broadcast relies on: with eight users submitting at once, the listener hears seqs
	 * 1, 2, 3, ... exactly in order, never 18 before 17.
	 */
	@Test
	void concurrentCommitsAreAnnouncedInExactSeqOrder() throws Exception {
		List<Long> heardSeqs = Collections.synchronizedList(new ArrayList<>());
		DocumentEditor editor = editor(ops, (documentId, seq, op) -> heardSeqs.add(seq));
		int users = 8;
		int opsEach = 50;

		var start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(users);
		try {
			List<Future<?>> futures = new ArrayList<>();
			for (int u = 0; u < users; u++) {
				List<Insert> typing = new LocalReplica("user" + u).insertText(0, "x".repeat(opsEach));
				futures.add(pool.submit(() -> {
					start.await();
					for (Insert op : typing) {
						assertThat(editor.submit(doc, op)).isInstanceOf(Committed.class);
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> future : futures) {
				future.get(60, TimeUnit.SECONDS);
			}
		} finally {
			pool.shutdownNow();
		}

		assertThat(heardSeqs).containsExactlyElementsOf(LongStream.rangeClosed(1, users * opsEach).boxed().toList());
	}

	private DocumentEditor editor(OpLogRepository repository, CommitListener... listeners) {
		return new DocumentEditor(repository, new OpenDocuments(repository), transactionManager, List.of(listeners));
	}
}
