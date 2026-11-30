package io.github.impranav14.collab.crdt;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A replica that a user types into: an {@link RgaDocument} plus the replica ID that this replica's
 * own operations carry. It turns "the user typed {@code c} at visible position {@code i}" into an
 * {@link Insert} that refers to elements by ID, applies it locally at once, and returns it so the
 * caller can send it to everyone else.
 *
 * <p>A separate class rather than methods on {@link RgaDocument} (Entry 036): the server's replica
 * of a document only applies operations and must never create any, and with this split it has no
 * way to. Anything that can create operations has to be given a replica ID.
 *
 * <p>Uniqueness of the IDs it creates relies on assumption A-1: no other live replica uses the same
 * replica ID. Within this replica, every new op takes {@code clock + 1}, so its Lamport values
 * strictly increase. Not thread-safe (A-3).
 */
public final class LocalReplica {

	private final String replicaId;
	private final RgaDocument document = new RgaDocument();

	public LocalReplica(String replicaId) {
		if (!OpId.isValidReplicaId(replicaId)) {
			throw new IllegalArgumentException("invalid replicaId: '" + replicaId + "'");
		}
		this.replicaId = replicaId;
	}

	/**
	 * The user inserts {@code codePoint} so that it ends up at visible position {@code index}.
	 *
	 * <p>The new element goes right after the visible element at {@code index - 1} (or after HEAD
	 * when {@code index} is 0). Its ID is {@code clock + 1}, larger than every ID this replica has
	 * seen, so the skip rule stops at once and the element lands directly after that parent, before
	 * any tombstones that follow it. That is exactly visible position {@code index}.
	 *
	 * @return the operation to send to other replicas
	 * @throws IndexOutOfBoundsException unless {@code 0 <= index <= visibleLength()}
	 * @throws IllegalArgumentException  if {@code codePoint} is not a Unicode scalar value
	 */
	public Insert insert(int index, int codePoint) {
		Objects.checkIndex(index, document.visibleLength() + 1);
		OpId after = index == 0 ? OpId.HEAD : document.visibleIdAt(index - 1);
		Insert op = new Insert(nextId(), after, codePoint);
		applyOwn(op);
		return op;
	}

	/**
	 * Types {@code text} starting at visible position {@code index}, one code point at a time. Each
	 * character is inserted after the previous one, so the run forms one chain and stays together
	 * even if someone else types at the same spot concurrently.
	 *
	 * <p>All or nothing: everything is validated before the first character is inserted. A Java
	 * String can hold a lone surrogate; failing halfway would leave characters in this replica whose
	 * operations were never returned, so they would never be sent, and this replica would differ
	 * from every other one forever.
	 *
	 * @return the operations to send, in order (each depends on the one before)
	 * @throws IllegalArgumentException if {@code text} contains a lone surrogate; nothing is inserted
	 */
	public List<Insert> insertText(int index, String text) {
		Objects.requireNonNull(text, "text");
		Objects.checkIndex(index, document.visibleLength() + 1);
		int[] codePoints = text.codePoints().toArray();
		for (int codePoint : codePoints) {
			if (!Insert.isUnicodeScalarValue(codePoint)) {
				throw new IllegalArgumentException("text contains a lone surrogate: " + codePoint);
			}
		}
		if (document.clock() > OpId.MAX_LAMPORT - codePoints.length) {
			throw new IllegalStateException("not enough Lamport values left for " + codePoints.length + " characters");
		}
		List<Insert> ops = new ArrayList<>(codePoints.length);
		int position = index;
		for (int codePoint : codePoints) {
			ops.add(insert(position++, codePoint));
		}
		return ops;
	}

	/**
	 * The user deletes the character at visible position {@code index}.
	 *
	 * @return the operation to send to other replicas
	 * @throws IndexOutOfBoundsException unless {@code 0 <= index < visibleLength()}
	 */
	public Delete delete(int index) {
		Objects.checkIndex(index, document.visibleLength());
		Delete op = new Delete(nextId(), document.visibleIdAt(index));
		applyOwn(op);
		return op;
	}

	/** Applies an operation from another replica (or a re-delivery of our own). */
	public ApplyResult apply(Operation op) {
		return document.apply(op);
	}

	public String text() {
		return document.text();
	}

	public int visibleLength() {
		return document.visibleLength();
	}

	public long clock() {
		return document.clock();
	}

	public String replicaId() {
		return replicaId;
	}

	/** For tests in this package: the full internal state, tombstones included. */
	List<RgaDocument.Element> elements() {
		return document.elements();
	}

	private OpId nextId() {
		long clock = document.clock();
		if (clock >= OpId.MAX_LAMPORT) {
			throw new IllegalStateException("Lamport clock exhausted at " + clock + "; no further edits possible");
		}
		return new OpId(clock + 1, replicaId);
	}

	/**
	 * Our own fresh op always applies: its ID is new, and its parent or target is an element we
	 * just looked up. Any other outcome is a bug in this class, so fail loudly.
	 */
	private void applyOwn(Operation op) {
		ApplyResult result = document.apply(op);
		if (!(result instanceof ApplyResult.Applied)) {
			throw new IllegalStateException("own operation " + op + " was not applied: " + result);
		}
	}
}
