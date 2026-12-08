package io.github.impranav14.collab.document;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.github.impranav14.collab.crdt.ApplyResult;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.crdt.RgaDocument;
import io.github.impranav14.collab.document.OpenDocuments.Holder;
import io.github.impranav14.collab.document.SubmitResult.Committed;
import io.github.impranav14.collab.document.SubmitResult.Duplicate;
import io.github.impranav14.collab.document.SubmitResult.Rejected;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Accepts CRDT operations for a document: the event-sourcing write path (Phase 4).
 *
 * <p>The protocol for one op, all inside the document's lock ({@code synchronized (holder)}):
 * <ol>
 * <li>Make sure the in-memory replica is loaded (replay the log on first use).</li>
 * <li>One transaction:
 *   <ol>
 *   <li>reserve the next seq N (this locks the document row, D-029);</li>
 *   <li><b>catch the replica up</b> (Phase 7, D-063): another instance may have committed ops this
 *   instance's memory hasn't seen. Holding the row lock, every seq below N is committed, so reading
 *   {@code (lastSeq, N-1]} from the log and applying it makes memory exactly the log's prefix;</li>
 *   <li>look the op ID up (D-031): a duplicate rolls back;</li>
 *   <li>{@code check} the op against the now-current memory, changing nothing: missing dependency
 *   or invalid rolls back (no seq used; D-030 amended: it costs a short transaction now);</li>
 *   <li>append the op. COMMIT.</li>
 *   </ol></li>
 * <li>Only after COMMIT: apply the op to memory, so memory is never ahead of the log.</li>
 * <li>Still under the lock: tell every {@link CommitListener} (D-043), so they hear about a
 * document's ops in seq order and only once they are durable. Ops caught up from other instances
 * are not announced again: their own instance announced them.</li>
 * </ol>
 *
 * <p><b>Why check inside the transaction (Phase 7).</b> With one instance, memory was always
 * current, so checking before the transaction was safe and free. With several, memory can be
 * behind: an op building on a character committed through another instance would have been
 * rejected as a missing dependency. Only after taking the row lock can we know memory is complete.
 *
 * <p><b>Why the Java lock wraps the transaction.</b> Memory must apply ops in seq order. With
 * {@code @Transactional}, the proxy commits after the method returns, so a lock inside the method
 * would be released before COMMIT, and another thread could commit and apply seq N+1 before this
 * one applies seq N. {@link TransactionTemplate} puts COMMIT inside the locked block, visibly. The
 * lock is taken before a database connection is borrowed, so threads waiting for a document never
 * sit on pool connections.
 *
 * <p><b>Never inside a caller's transaction.</b> {@link #refuseCallersTransaction()} throws if one
 * is active. Joining it (PROPAGATION_REQUIRED's normal behaviour) would delay our COMMIT until the
 * caller's, so memory would run ahead of the log. Not PROPAGATION_REQUIRES_NEW either: if the
 * caller's transaction held the document row's lock, our new transaction would wait for it while it
 * waits for us, a hang PostgreSQL cannot detect. Not PROPAGATION_NEVER: that runs <em>without</em>
 * a transaction (each statement auto-commits), which is what the first version did by mistake.
 */
@Service
public class DocumentEditor {

	private static final Logger log = LoggerFactory.getLogger(DocumentEditor.class);

	private final OpLogRepository ops;
	private final OpenDocuments openDocuments;
	private final TransactionTemplate writeTx;
	private final TransactionTemplate readTx;
	private final List<CommitListener> commitListeners;

	/**
	 * @param commitListeners every {@link CommitListener} bean (Spring passes all of them; none is
	 *                        fine); told about each new commit, in this order
	 */
	DocumentEditor(OpLogRepository ops, OpenDocuments openDocuments, PlatformTransactionManager transactionManager,
		List<CommitListener> commitListeners) {
		this.ops = ops;
		this.openDocuments = openDocuments;
		this.commitListeners = List.copyOf(commitListeners);

		// Default propagation (REQUIRED). With no caller transaction (enforced below) it always
		// starts a new one, which commits when execute() returns.
		this.writeTx = new TransactionTemplate(transactionManager);

		// Replay reads last_seq and every row; REPEATABLE READ makes both come from one snapshot,
		// so a commit landing between the two statements cannot look like corruption.
		this.readTx = new TransactionTemplate(transactionManager);
		this.readTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.readTx.setReadOnly(true);
	}

	/**
	 * Submits one op (already shape-checked by its constructor).
	 *
	 * @throws DocumentNotFoundException if the document does not exist
	 * @throws CorruptLogException       if the document's log cannot be replayed
	 * @throws org.springframework.dao.DataAccessException if the database fails; nothing was
	 *         committed and memory is unchanged, so the client may resend the same op
	 */
	public SubmitResult submit(UUID documentId, Operation op) {
		Objects.requireNonNull(op, "op");
		refuseCallersTransaction();
		Holder holder = openDocuments.holder(documentId);
		synchronized (holder) {
			ensureLoaded(documentId, holder);

			ApplyResult[] checked = new ApplyResult[1];
			SubmitResult outcome = writeTx.execute(status -> {
				// Reserve first: from here until COMMIT the document row is locked, so no other
				// instance can commit for this document, and every smaller seq is already committed.
				long seq = ops.nextSeq(documentId).orElseThrow(() -> new DocumentNotFoundException(documentId));
				catchUp(documentId, holder, seq - 1);

				Optional<StoredOp> existing = ops.findByOpId(documentId, op.id());
				if (existing.isPresent()) {
					status.setRollbackOnly(); // give the seq back: no gap
					return existing.get().op().equals(op)
						? new Duplicate(existing.get().seq())
						: new Rejected(new ApplyResult.Invalid("op id " + op.id() + " is already used by a different op"));
				}
				ApplyResult expected = holder.replica.check(op);
				if (expected instanceof ApplyResult.MissingDependency || expected instanceof ApplyResult.Invalid) {
					status.setRollbackOnly();
					return new Rejected(expected);
				}
				checked[0] = expected;
				ops.append(documentId, seq, op);
				return new Committed(seq);
			});
			// COMMIT has happened (or the transaction rolled back, for a duplicate or rejection).

			if (outcome instanceof Committed(long seq)) {
				ApplyResult expected = checked[0];
				ApplyResult applied = holder.replica.apply(op);
				if (applied.equals(expected)) {
					holder.lastSeq = seq;
				} else {
					// Cannot happen while the lock is held: nothing changed memory since check().
					// If it ever does, memory no longer matches the log; the log is right, so drop
					// the cache and let the next user rebuild it. The op itself is committed.
					log.error("document {}: seq {} {} applied as {} but check said {}; cache dropped",
						documentId, seq, op, applied, expected);
					holder.invalidate();
				}
				// Still under the lock, so listeners hear about a document's ops in seq order (D-043).
				// The op is committed either way, so it is announced either way.
				notifyListeners(documentId, seq, op);
			}
			return outcome;
		}
	}

	/** Caller holds the document's lock. A listener's failure must not undo or fail a committed op. */
	private void notifyListeners(UUID documentId, long seq, Operation op) {
		for (CommitListener listener : commitListeners) {
			try {
				listener.committed(documentId, seq, op);
			} catch (RuntimeException e) {
				log.error("commit listener {} failed for document {} seq {}; the op stays committed,"
					+ " and anyone who missed the announcement catches up from the log", listener, documentId, seq, e);
			}
		}
	}

	/**
	 * The current text and the seq it reflects, loading the document if needed and catching up with
	 * whatever other instances committed since.
	 */
	public Content content(UUID documentId) {
		refuseCallersTransaction();
		Holder holder = openDocuments.holder(documentId);
		synchronized (holder) {
			ensureLoaded(documentId, holder);
			readTx.executeWithoutResult(status -> {
				long lastSeq = ops.lastSeq(documentId).orElseThrow(() -> new DocumentNotFoundException(documentId));
				catchUp(documentId, holder, lastSeq);
			});
			return new Content(holder.replica.text(), holder.lastSeq);
		}
	}

	/** Most rows read per query while catching up. */
	private static final int CATCH_UP_PAGE = 1000;

	/**
	 * Applies the committed ops {@code (holder.lastSeq, upTo]} to the cached replica, in seq order
	 * (D-063). Caller holds the holder's lock and runs inside a transaction that can see every one of
	 * them (in {@link #submit}: after taking the row lock, so all of them are committed).
	 *
	 * <p>Each op is checked like a replayed op ({@link #load}); anything else means the log is not
	 * what it should be. A failure leaves memory at a valid prefix of the log (an op that doesn't apply
	 * changes nothing).
	 */
	private void catchUp(UUID documentId, Holder holder, long upTo) {
		while (holder.lastSeq < upTo) {
			List<StoredOp> page = ops.readAfter(documentId, holder.lastSeq, CATCH_UP_PAGE);
			if (page.isEmpty()) {
				throw new CorruptLogException(documentId, "seq " + (holder.lastSeq + 1) + " is missing (last_seq is at least " + upTo + ")");
			}
			for (StoredOp entry : page) {
				if (entry.seq() > upTo) {
					return;
				}
				if (entry.seq() != holder.lastSeq + 1) {
					throw new CorruptLogException(documentId, "expected seq " + (holder.lastSeq + 1) + " but found " + entry.seq());
				}
				ApplyResult result = holder.replica.apply(entry.op());
				if (!(result instanceof ApplyResult.Applied || result instanceof ApplyResult.AlreadyDeleted)) {
					throw new CorruptLogException(documentId, "seq " + entry.seq() + " " + entry.op() + " catches up as " + result);
				}
				holder.lastSeq = entry.seq();
			}
		}
	}

	public record Content(String text, long lastSeq) {
	}

	/**
	 * One page of the committed log: the ops with {@code afterSeq < seq}, at most {@code limit},
	 * plus the document's {@code last_seq} at the same moment (D-042). A client pages until it has
	 * reached {@code lastSeq}.
	 *
	 * <p>Reads the database only, never the cache, and takes no document lock: the log is the
	 * truth and is append-only. Both reads run in one REPEATABLE READ snapshot, so {@code lastSeq}
	 * and the rows agree even while other ops commit. The page is checked to be gap-free
	 * ({@code afterSeq + 1, afterSeq + 2, ...} up to {@code min(lastSeq, afterSeq + limit)}): a
	 * client would otherwise be handed a hole and believe it was complete.
	 *
	 * @throws DocumentNotFoundException if the document does not exist
	 * @throws CorruptLogException       if the stored seqs have a gap
	 */
	public LogPage logAfter(UUID documentId, long afterSeq, int limit) {
		if (afterSeq < 0 || limit < 1) {
			throw new IllegalArgumentException("afterSeq must be >= 0 and limit >= 1");
		}
		refuseCallersTransaction();
		return readTx.execute(status -> {
			long lastSeq = ops.lastSeq(documentId).orElseThrow(() -> new DocumentNotFoundException(documentId));
			List<StoredOp> page = ops.readAfter(documentId, afterSeq, limit);
			long expected = afterSeq + 1;
			for (StoredOp entry : page) {
				if (entry.seq() != expected) {
					throw new CorruptLogException(documentId, "expected seq " + expected + " but found " + entry.seq());
				}
				expected++;
			}
			long shouldEndAt = Math.max(afterSeq, Math.min(lastSeq, afterSeq + limit));
			if (expected - 1 != shouldEndAt) {
				throw new CorruptLogException(documentId,
					"page after " + afterSeq + " ends at " + (expected - 1) + " but last_seq is " + lastSeq);
			}
			return new LogPage(page, lastSeq);
		});
	}

	/** See {@link #logAfter}. */
	public record LogPage(List<StoredOp> ops, long lastSeq) {
	}

	private static void refuseCallersTransaction() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalTransactionStateException(
				"DocumentEditor runs its own transactions and must not be called inside another one");
		}
	}

	/** Caller holds the holder's lock. */
	private void ensureLoaded(UUID documentId, Holder holder) {
		if (holder.isLoaded()) {
			return;
		}
		Loaded loaded = readTx.execute(status -> load(documentId));
		holder.replica = loaded.replica();
		holder.lastSeq = loaded.lastSeq();
	}

	private record Loaded(RgaDocument replica, long lastSeq) {
	}

	/**
	 * Rebuilds the document by replaying its log in seq order: the event-sourcing read path.
	 * Fails instead of returning anything it cannot vouch for:
	 * a missing seq, a stored op that does not apply, or last_seq disagreeing with the rows.
	 */
	private Loaded load(UUID documentId) {
		long lastSeq = ops.lastSeq(documentId).orElseThrow(() -> new DocumentNotFoundException(documentId));
		List<StoredOp> logEntries;
		try {
			logEntries = ops.readAll(documentId);
		} catch (IllegalArgumentException e) {
			// A row the database accepted but the CRDT constructors reject.
			throw new CorruptLogException(documentId, "a stored op is not valid", e);
		}

		RgaDocument replica = new RgaDocument();
		long expectedSeq = 1;
		for (StoredOp entry : logEntries) {
			if (entry.seq() != expectedSeq) {
				throw new CorruptLogException(documentId, "expected seq " + expectedSeq + " but found " + entry.seq());
			}
			ApplyResult result = replica.apply(entry.op());
			// Applied, or AlreadyDeleted for a committed delete of an already-deleted element (D-031).
			if (!(result instanceof ApplyResult.Applied || result instanceof ApplyResult.AlreadyDeleted)) {
				throw new CorruptLogException(documentId, "seq " + entry.seq() + " " + entry.op() + " replays as " + result);
			}
			expectedSeq++;
		}
		if (expectedSeq - 1 != lastSeq) {
			throw new CorruptLogException(documentId, "last_seq is " + lastSeq + " but the log ends at " + (expectedSeq - 1));
		}
		return new Loaded(replica, lastSeq);
	}
}
