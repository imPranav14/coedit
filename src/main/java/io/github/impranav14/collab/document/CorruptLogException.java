package io.github.impranav14.collab.document;

import java.util.UUID;

/**
 * A document's operation log cannot be replayed into a trustworthy state: a seq is missing,
 * {@code last_seq} disagrees with the rows, or a stored op does not apply cleanly. The document is
 * then refused (nothing is cached), because serving a partly rebuilt document would show users
 * text that the log does not support. Recovering needs a person: the log is the source of truth.
 */
public class CorruptLogException extends RuntimeException {

	CorruptLogException(UUID documentId, String problem) {
		super("operation log of document " + documentId + " is corrupt: " + problem);
	}

	CorruptLogException(UUID documentId, String problem, Throwable cause) {
		super("operation log of document " + documentId + " is corrupt: " + problem, cause);
	}
}
