package io.github.impranav14.collab.document;

import java.util.UUID;

/**
 * A rename named a version that is not the document's current one (D-017): usually someone else
 * renamed it first. Mapped to HTTP 409; the client should re-read, decide, and retry with
 * {@link #currentVersion()}.
 */
public class StaleDocumentVersionException extends RuntimeException {

	private final UUID id;
	private final long expectedVersion;
	private final long currentVersion;

	StaleDocumentVersionException(UUID id, long expectedVersion, long currentVersion) {
		super("Document " + id + " is at version " + currentVersion + ", not " + expectedVersion);
		this.id = id;
		this.expectedVersion = expectedVersion;
		this.currentVersion = currentVersion;
	}

	public UUID id() {
		return id;
	}

	public long expectedVersion() {
		return expectedVersion;
	}

	public long currentVersion() {
		return currentVersion;
	}

}
