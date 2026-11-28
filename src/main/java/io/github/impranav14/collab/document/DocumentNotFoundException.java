package io.github.impranav14.collab.document;

import java.util.UUID;

/**
 * No document has this id. Mapped to HTTP 404 by the web layer.
 *
 * <p>Unchecked (extends RuntimeException): callers can't do anything useful with it except let
 * it travel up to the HTTP layer, so forcing every caller to declare it would add noise. Spring
 * also rolls a transaction back on unchecked exceptions by default, but not on checked ones.
 * Public because the exception handler lives in another package.
 */
public class DocumentNotFoundException extends RuntimeException {

	private final UUID id;

	DocumentNotFoundException(UUID id) {
		super("Document " + id + " not found");
		this.id = id;
	}

	public UUID id() {
		return id;
	}

}
