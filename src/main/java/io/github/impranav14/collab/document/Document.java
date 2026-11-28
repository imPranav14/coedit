package io.github.impranav14.collab.document;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A document's metadata, as stored in one row of the {@code documents} table.
 * Content is not here: it arrives with the operation log in Phase 4.
 *
 * <p>{@code Instant} because {@code timestamptz} is an absolute point in time with no time zone
 * attached; formatting it for a person is the client's job.
 *
 * @param version incremented by every rename; used for optimistic locking (D-017)
 */
record Document(UUID id, String title, long version, Instant createdAt, Instant updatedAt) {

	/** Same limit as the documents_title_max_len CHECK in V1. */
	static final int MAX_TITLE_LENGTH = 200;

	/** No control characters (NUL, tab, newline...): Postgres text cannot even store NUL. */
	static final String TITLE_PATTERN = "[^\\p{Cc}]*";

	// Compact constructor: runs before the fields are assigned. The columns are NOT NULL, so a
	// null here means a mapping bug, and it should fail where it happens, not three calls later.
	Document {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(title, "title");
		Objects.requireNonNull(createdAt, "createdAt");
		Objects.requireNonNull(updatedAt, "updatedAt");
	}

}
