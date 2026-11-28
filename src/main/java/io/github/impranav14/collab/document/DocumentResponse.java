package io.github.impranav14.collab.document;

import java.time.Instant;
import java.util.UUID;

/**
 * The JSON shape of a document in API responses. Separate from {@link Document} so the wire
 * format can stay stable when the domain or table changes (Phase 4 adds content), and so a new
 * column never leaks into the API by accident. Jackson writes Instants as ISO-8601 UTC strings,
 * for example "2026-11-28T08:39:12.345678Z".
 */
record DocumentResponse(UUID id, String title, long version, Instant createdAt, Instant updatedAt) {

	static DocumentResponse from(Document doc) {
		return new DocumentResponse(doc.id(), doc.title(), doc.version(), doc.createdAt(), doc.updatedAt());
	}

}
