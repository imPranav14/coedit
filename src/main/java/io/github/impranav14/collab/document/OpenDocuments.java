package io.github.impranav14.collab.document;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import io.github.impranav14.collab.crdt.RgaDocument;
import org.springframework.stereotype.Component;

/**
 * The in-memory replicas of the documents this instance has opened: a cache, never the truth.
 * Everything here can be rebuilt from the operation log (D-002).
 *
 * <p>One {@link Holder} per document, created on first use and kept for the life of the process.
 * The holder is also the document's lock: {@link DocumentEditor} does everything for a document
 * inside {@code synchronized (holder)}. Limitation: holders are never evicted, so memory grows with
 * the number of documents opened since startup (revisit in Phase 8/10).
 */
@Component
class OpenDocuments {

	private final ConcurrentHashMap<UUID, Holder> holders = new ConcurrentHashMap<>();
	private final OpLogRepository ops;

	OpenDocuments(OpLogRepository ops) {
		this.ops = ops;
	}

	/**
	 * The holder for an existing document; creating it is cheap (no replay; that happens later,
	 * under the holder's lock). {@code computeIfAbsent} runs its function while blocking part of the
	 * map, so it must stay this quick: a replay inside it would stall unrelated documents.
	 *
	 * <p>Unknown IDs are refused <em>before</em> a holder is created, so random IDs cannot fill the
	 * map. That check and the insert are not atomic, which is safe only because documents are never
	 * deleted: once a document exists, it exists forever. If deletion is ever added, revisit this.
	 *
	 * @throws DocumentNotFoundException if no such document exists
	 */
	Holder holder(UUID documentId) {
		Holder existing = holders.get(documentId);
		if (existing != null) {
			return existing;
		}
		if (ops.lastSeq(documentId).isEmpty()) {
			throw new DocumentNotFoundException(documentId);
		}
		return holders.computeIfAbsent(documentId, _ -> new Holder());
	}

	/** Number of documents with a holder. For tests. */
	int size() {
		return holders.size();
	}

	/**
	 * One document's cached replica, and the lock for everything done to it on this instance.
	 * Every field is guarded by {@code this}: read and write them only inside
	 * {@code synchronized (holder)}.
	 */
	static final class Holder {
		/** Null until loaded, and again after {@link #invalidate()}: the next user replays the log. */
		RgaDocument replica;
		/** The seq of the last op applied to {@link #replica}. */
		long lastSeq;

		boolean isLoaded() {
			return replica != null;
		}

		/** Drop the cache; the log is still right, so the next use rebuilds from it. */
		void invalidate() {
			replica = null;
			lastSeq = 0;
		}
	}
}
