package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import io.github.impranav14.collab.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

/**
 * DocumentService against a real PostgreSQL 18, rolled back after each test. The service's own
 * {@code @Transactional} on rename joins the test's transaction (propagation REQUIRED, the
 * default) instead of starting and committing its own.
 */
@IntegrationTest
@Transactional
class DocumentServiceTests {

	@Autowired
	private DocumentService service;

	@Test
	void createThenGetReturnsTheSameDocument() {
		Document created = service.create("Design notes");

		assertThat(service.get(created.id())).isEqualTo(created);
	}

	@Test
	void getOfUnknownIdThrowsNotFound() {
		UUID unknown = UUID.randomUUID();

		assertThatThrownBy(() -> service.get(unknown))
			.isInstanceOfSatisfying(DocumentNotFoundException.class, e -> assertThat(e.id()).isEqualTo(unknown));
	}

	@Test
	void listNewestAcceptsTheLimitBoundaries() {
		service.create("A");
		service.create("B");

		assertThat(service.listNewest(1)).extracting(Document::title).containsExactly("B");
		assertThat(service.listNewest(DocumentService.MAX_LIST_LIMIT)).hasSize(2);
	}

	@Test
	void listNewestRejectsLimitsOutsideTheRange() {
		assertThatThrownBy(() -> service.listNewest(0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.listNewest(DocumentService.MAX_LIST_LIMIT + 1))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void renameWithCurrentVersionSucceeds() {
		Document doc = service.create("Design notes");

		Document renamed = service.rename(doc.id(), "Design notes v2", 0);

		assertThat(renamed.title()).isEqualTo("Design notes v2");
		assertThat(renamed.version()).isEqualTo(1);
	}

	@Test
	void renameWithStaleVersionThrowsWithTheCurrentVersion() {
		// Alice and Bob both read version 0; Alice renames first.
		Document doc = service.create("Design notes");
		service.rename(doc.id(), "Design notes v2", 0);

		assertThatThrownBy(() -> service.rename(doc.id(), "Draft", 0))
			.isInstanceOfSatisfying(StaleDocumentVersionException.class, e -> {
				assertThat(e.id()).isEqualTo(doc.id());
				assertThat(e.expectedVersion()).isZero();
				assertThat(e.currentVersion()).isEqualTo(1);
			});
		assertThat(service.get(doc.id()).title()).isEqualTo("Design notes v2");
	}

	@Test
	void renameWithAVersionThatNeverExistedIsAlsoStale() {
		Document doc = service.create("Design notes");

		assertThatThrownBy(() -> service.rename(doc.id(), "Draft", 5))
			.isInstanceOfSatisfying(StaleDocumentVersionException.class,
				e -> assertThat(e.currentVersion()).isZero());
	}

	@Test
	void renameOfUnknownIdThrowsNotFoundNotStale() {
		UUID unknown = UUID.randomUUID();

		assertThatThrownBy(() -> service.rename(unknown, "Draft", 0))
			.isInstanceOfSatisfying(DocumentNotFoundException.class, e -> assertThat(e.id()).isEqualTo(unknown));
	}

}
