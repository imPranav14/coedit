package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.CrdtInternals;
import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.OpId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Replay refuses a log it cannot vouch for (the checks in {@code DocumentEditor.load}).
 *
 * <p>Each test commits a small history, damages the database directly with SQL, then asks a
 * <em>fresh</em> editor (empty memory, as after a restart) to load the document. The load must
 * fail with {@link CorruptLogException}, cache nothing, and work again once the data is repaired.
 *
 * <p>Not testable: the branch for a row the database accepts but the CRDT constructors reject.
 * V2's CHECKs mirror the constructors, so no such row can be written; the branch is defensive.
 */
@IntegrationTest
class CorruptLogTests {

	// Three inserts at the start of the document. None refers to another, so any one of them can be
	// deleted from the log without the foreign key objecting.
	private static final Insert A = new Insert(new OpId(1, "a"), OpId.HEAD, 'a');
	private static final Insert B = new Insert(new OpId(2, "a"), OpId.HEAD, 'b');
	private static final Insert C = new Insert(new OpId(3, "a"), OpId.HEAD, 'c');

	@Autowired
	private DocumentEditor editor;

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
	void documentWithThreeOps() {
		doc = documents.insert("corrupt log test").id();
		editor.submit(doc, A);
		editor.submit(doc, B);
		editor.submit(doc, C);
		assertThat(editor.content(doc)).isEqualTo(new DocumentEditor.Content("cba", 3));
	}

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	@ParameterizedTest(name = "last_seq = {0}")
	@ValueSource(longs = {2, 5})
	void lastSeqThatDisagreesWithTheRowsIsRefusedAndNothingIsCached(long wrongLastSeq) {
		setLastSeq(wrongLastSeq);
		var restarted = freshEditor();

		assertThatThrownBy(() -> restarted.editor().content(doc))
			.isInstanceOf(CorruptLogException.class)
			.hasMessageContaining("last_seq is " + wrongLastSeq + " but the log ends at 3");
		assertThat(isLoaded(restarted.openDocuments())).as("nothing cached").isFalse();
		assertThatThrownBy(() -> restarted.editor().submit(doc, new Insert(new OpId(4, "a"), A.id(), 'x')))
			.as("submits are refused too").isInstanceOf(CorruptLogException.class);

		setLastSeq(3); // repaired
		assertThat(restarted.editor().content(doc)).isEqualTo(new DocumentEditor.Content("cba", 3));
	}

	@Test
	void aMissingRowIsRefused() {
		jdbc.sql("DELETE FROM document_ops WHERE document_id = :doc AND seq = 2").param("doc", doc).update();

		assertThatThrownBy(() -> freshEditor().editor().content(doc))
			.isInstanceOf(CorruptLogException.class)
			.hasMessageContaining("expected seq 2 but found 3");
	}

	@Test
	void aStoredOpThatDoesNotReplayIsRefused() {
		// The database's documented blind spot (D-032): a delete aimed at another delete's ID passes
		// the foreign key, because that ID exists in the log. Written behind the editor's back.
		var deleteA = new Delete(new OpId(4, "a"), A.id());
		editor.submit(doc, deleteA);
		var deleteOfADelete = new Delete(new OpId(5, "b"), deleteA.id());
		long seq = ops.nextSeq(doc).orElseThrow();
		ops.append(doc, seq, deleteOfADelete);

		assertThatThrownBy(() -> freshEditor().editor().content(doc))
			.isInstanceOf(CorruptLogException.class)
			.hasMessageContaining("seq 5")
			.hasMessageContaining("MissingDependency");
	}

	/**
	 * The cache-drop path: when a cache is invalidated (DocumentEditor does this if memory ever
	 * disagrees with what it just committed), the next use rebuilds exactly the same state.
	 */
	@Test
	void anInvalidatedCacheIsRebuiltToTheSameState() {
		editor.submit(doc, new Delete(new OpId(4, "b"), B.id()));
		OpenDocuments openDocuments = new OpenDocuments(ops);
		var own = new DocumentEditor(ops, openDocuments, transactionManager, List.of());
		DocumentEditor.Content before = own.content(doc);
		OpenDocuments.Holder holder = openDocuments.holder(doc);
		Object elementsBefore;
		long clockBefore;
		synchronized (holder) {
			elementsBefore = CrdtInternals.elements(holder.replica);
			clockBefore = holder.replica.clock();
			holder.invalidate();
		}

		assertThat(own.content(doc)).isEqualTo(before).isEqualTo(new DocumentEditor.Content("ca", 4));
		synchronized (holder) {
			assertThat(CrdtInternals.elements(holder.replica)).isEqualTo(elementsBefore);
			assertThat(holder.replica.clock()).isEqualTo(clockBefore);
		}
	}

	// --- helpers --------------------------------------------------------------------------------

	private record Restarted(DocumentEditor editor, OpenDocuments openDocuments) {
	}

	/** An editor with empty memory, as after a restart, sharing the real database. */
	private Restarted freshEditor() {
		var openDocuments = new OpenDocuments(ops);
		return new Restarted(new DocumentEditor(ops, openDocuments, transactionManager, List.of()), openDocuments);
	}

	private boolean isLoaded(OpenDocuments openDocuments) {
		OpenDocuments.Holder holder = openDocuments.holder(doc);
		synchronized (holder) {
			return holder.isLoaded();
		}
	}

	private void setLastSeq(long value) {
		jdbc.sql("UPDATE documents SET last_seq = :v WHERE id = :doc").param("v", value).param("doc", doc).update();
	}
}
