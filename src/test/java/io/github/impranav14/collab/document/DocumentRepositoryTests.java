package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import io.github.impranav14.collab.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/**
 * DocumentRepository against a real PostgreSQL 18. Each test runs in a transaction that is
 * rolled back afterwards ({@code @Transactional} on a test class).
 *
 * <p>Two consequences of that single transaction, both checked or worked around below:
 * <ul>
 * <li>{@code now()} is the transaction's start time, so every row a test inserts has the same
 * {@code created_at}, and a rename cannot move {@code updated_at}. Timestamp movement is
 * tested over real HTTP in increment 4, where each request commits on its own.</li>
 * <li>Rows from one test must never be visible to another; {@link #tableStartsEmpty()} checks
 * that before every test.</li>
 * </ul>
 */
@IntegrationTest
@Transactional
class DocumentRepositoryTests {

	@Autowired
	private DocumentRepository repository;

	@Autowired
	private JdbcClient jdbc;

	/** Proves the rollback: if any earlier test had committed rows, this would fail. */
	@BeforeEach
	void tableStartsEmpty() {
		long rows = jdbc.sql("SELECT count(*) FROM documents").query(Long.class).single();
		assertThat(rows).as("rows left behind by an earlier test").isZero();
	}

	@Test
	void insertReturnsTheStoredRowWithDatabaseDefaults() {
		Document doc = repository.insert("Design notes");

		assertThat(doc.title()).isEqualTo("Design notes");
		assertThat(doc.id().version()).isEqualTo(7);
		assertThat(doc.version()).isZero();
		assertThat(doc.updatedAt()).isEqualTo(doc.createdAt());
	}

	@Test
	void findByIdReturnsWhatInsertStored() {
		Document inserted = repository.insert("Design notes");

		assertThat(repository.findById(inserted.id())).contains(inserted);
	}

	@Test
	void nonAsciiTitleRoundTripsUnchanged() {
		String title = "Résumé 日本語 ✏️";
		Document inserted = repository.insert(title);

		assertThat(repository.findById(inserted.id())).get().extracting(Document::title).isEqualTo(title);
	}

	@Test
	void findByIdOfUnknownIdIsEmpty() {
		assertThat(repository.findById(UUID.randomUUID())).isEmpty();
	}

	@Test
	void findNewestReturnsNewestFirstAndRespectsTheLimit() {
		Document a = repository.insert("A");
		Document b = repository.insert("B");
		Document c = repository.insert("C");

		// All three share created_at (one transaction), so this test exercises the id tie-breaker.
		// It passes because PostgreSQL 18's uuidv7() is monotonic within one database session.
		assertThat(List.of(a.createdAt(), b.createdAt())).containsOnly(c.createdAt());

		assertThat(repository.findNewest(2)).extracting(Document::title).containsExactly("C", "B");
		assertThat(repository.findNewest(10)).extracting(Document::title).containsExactly("C", "B", "A");
	}

	@Test
	void findNewestOnEmptyTableIsEmpty() {
		assertThat(repository.findNewest(10)).isEmpty();
	}

	@Test
	void updateTitleWithCurrentVersionRenamesAndIncrementsVersion() {
		Document doc = repository.insert("Design notes");

		Document renamed = repository.updateTitle(doc.id(), "Design notes v2", 0).orElseThrow();

		assertThat(renamed.id()).isEqualTo(doc.id());
		assertThat(renamed.title()).isEqualTo("Design notes v2");
		assertThat(renamed.version()).isEqualTo(1);
		assertThat(renamed.createdAt()).isEqualTo(doc.createdAt());
	}

	@Test
	void updateTitleWithStaleVersionChangesNothing() {
		// The Alice/Bob timeline from the plan, run sequentially: both saw version 0.
		Document doc = repository.insert("Design notes");
		repository.updateTitle(doc.id(), "Design notes v2", 0).orElseThrow(); // Alice: now version 1

		var bob = repository.updateTitle(doc.id(), "Draft", 0);                // Bob: still says 0

		assertThat(bob).isEmpty();
		Document current = repository.findById(doc.id()).orElseThrow();
		assertThat(current.title()).isEqualTo("Design notes v2");
		assertThat(current.version()).isEqualTo(1);
	}

	@Test
	void updateTitleOfUnknownIdIsEmpty() {
		assertThat(repository.updateTitle(UUID.randomUUID(), "x", 0)).isEmpty();
	}

}
