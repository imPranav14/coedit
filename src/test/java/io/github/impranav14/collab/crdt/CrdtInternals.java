package io.github.impranav14.collab.crdt;

import java.util.List;

/**
 * Test-only access to an {@link RgaDocument}'s internal state from tests in other packages.
 * Lives in the test sources, in the {@code crdt} package, so it may call package-private
 * {@code elements()} without widening the production API.
 *
 * <p>Why tests need it: two replicas are equal when their element lists are equal, tombstones and
 * all. Equal text can hide tombstones in different places (Phase 3, Entry 035).
 */
public final class CrdtInternals {

	private CrdtInternals() {
	}

	/** The full element list in document order. Compare two of these with equals. */
	public static List<?> elements(RgaDocument document) {
		return document.elements();
	}
}
