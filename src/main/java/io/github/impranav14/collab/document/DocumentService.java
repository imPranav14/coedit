package io.github.impranav14.collab.document;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Document use cases: the business rules sit here, the SQL sits in {@link DocumentRepository}.
 * Input shape (blank titles, lengths) is validated at the HTTP boundary before calls reach this
 * class, with the database CHECK constraints behind it.
 *
 * <p>Transactions: only {@link #rename} has one. The other methods each run a single SQL
 * statement, which Postgres already executes atomically; wrapping it in BEGIN/COMMIT would add
 * round trips and protect nothing (journal Entry 021).
 */
@Service
class DocumentService {

	static final int MAX_LIST_LIMIT = 100;

	private final DocumentRepository repository;

	DocumentService(DocumentRepository repository) {
		this.repository = repository;
	}

	Document create(String title) {
		return repository.insert(title);
	}

	Document get(UUID id) {
		return repository.findById(id).orElseThrow(() -> new DocumentNotFoundException(id));
	}

	/**
	 * @throws IllegalArgumentException if limit is outside 1..100. The HTTP layer rejects such
	 *         values with a 400 first, so reaching this means a programming error (a 500).
	 */
	List<Document> listNewest(int limit) {
		if (limit < 1 || limit > MAX_LIST_LIMIT) {
			throw new IllegalArgumentException("limit must be 1.." + MAX_LIST_LIMIT + ", was " + limit);
		}
		return repository.findNewest(limit);
	}

	/**
	 * Renames if {@code expectedVersion} is still current (D-017).
	 *
	 * <p>The version check happens inside the UPDATE. If it matches no row, a second query finds
	 * out why: no such document (404), or a different version (409). Any mismatch counts as
	 * stale, including a version from the future that never existed.
	 *
	 * <p>{@code @Transactional}: the two statements form one operation on one connection. At
	 * READ COMMITTED it guarantees nothing more in Phase 2 (the second query sees the latest
	 * committed row either way, and documents are never deleted); it marks the boundary that
	 * Phase 4's operation log extends. Spring applies it through a proxy, so it only takes effect
	 * when the method is called from another bean, never via {@code this.rename(...)}.
	 */
	@Transactional
	Document rename(UUID id, String newTitle, long expectedVersion) {
		Optional<Document> renamed = repository.updateTitle(id, newTitle, expectedVersion);
		if (renamed.isPresent()) {
			return renamed.get();
		}
		Document current = repository.findById(id).orElseThrow(() -> new DocumentNotFoundException(id));
		throw new StaleDocumentVersionException(id, expectedVersion, current.version());
	}

}
