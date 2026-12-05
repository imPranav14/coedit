package io.github.impranav14.collab.crdt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One replica of one document, as an RGA sequence CRDT (D-021).
 *
 * <p><b>Structure (D-024).</b> A singly linked list of nodes in document order, starting at a
 * virtual {@link OpId#HEAD} node, plus a map from element ID to node. Deleted elements stay in the
 * list as tombstones (I4), because concurrent inserts may still reference them.
 *
 * <p><b>Why replicas converge.</b> Every element hangs off the element it was inserted after,
 * forming a tree rooted at HEAD. The list order is always a depth-first walk of that tree, visiting
 * children largest ID first (invariant I3). That walk depends only on <em>which</em> inserts exist,
 * not on the order they arrived in. Deletes only set a flag, so they commute and are idempotent.
 * Same set of operations, therefore same list, same text.
 *
 * <p><b>Costs.</b> A remote insert is O(1) to find its parent, plus a skip over larger siblings
 * and their subtrees (usually none, since ordinary typing has no concurrent siblings). A delete is
 * O(1). {@link #text()} is O(n), where n counts tombstones too.
 *
 * <p><b>Not thread-safe</b> (assumption A-3). It mutates a {@code HashMap} and linked nodes with no
 * locking; the caller must make sure only one thread uses an instance at a time.
 */
public final class RgaDocument {

	private final Node head = new Node(OpId.HEAD, OpId.HEAD, 0);
	private final Map<OpId, Node> index = new HashMap<>();
	private long clock;
	private int visibleLength;

	/**
	 * Applies an operation received from any replica, including a re-delivered one.
	 *
	 * <p>It is {@link #check} followed by the change that answer describes, so the two can never
	 * disagree. Rejections ({@link ApplyResult.MissingDependency}, {@link ApplyResult.Invalid}) and
	 * {@link ApplyResult.Duplicate} change nothing (I6). {@link ApplyResult.AlreadyDeleted} changes
	 * only the clock: the delete is a real op, so its Lamport value counts (I5).
	 */
	public ApplyResult apply(Operation op) {
		ApplyResult result = check(op);
		switch (op) {
			case Insert insert when result instanceof ApplyResult.Applied -> integrate(insert);
			case Delete delete when result instanceof ApplyResult.Applied -> {
				Node node = index.get(delete.target());
				node.deleted = true;
				visibleLength--;
				advanceClock(delete.id());
			}
			case Delete delete when result instanceof ApplyResult.AlreadyDeleted -> advanceClock(delete.id());
			default -> {
				// Duplicate, MissingDependency, Invalid: nothing to change.
			}
		}
		return result;
	}

	/**
	 * What {@link #apply} would return for {@code op}, without changing anything (D-030).
	 *
	 * <p>The server (Phase 4) needs the answer <em>before</em> committing an op to the log, but may
	 * change memory only <em>after</em> the commit, so that memory is never ahead of the log.
	 * {@link ApplyResult.Applied} here means "would be applied".
	 */
	public ApplyResult check(Operation op) {
		Objects.requireNonNull(op, "op");
		return switch (op) {
			case Insert insert -> checkInsert(insert);
			case Delete delete -> checkDelete(delete);
		};
	}

	private ApplyResult checkInsert(Insert op) {
		// Seen this ID before? Identical content means a re-delivery; anything else means two
		// different inserts claim one ID, which only a buggy or malicious replica produces.
		Node existing = index.get(op.id());
		if (existing != null) {
			if (existing.after.equals(op.after()) && existing.codePoint == op.codePoint()) {
				return new ApplyResult.Duplicate();
			}
			return new ApplyResult.Invalid("id " + op.id() + " is already used by a different insert");
		}
		// The element to insert after must already be here (D-022).
		if (!op.after().isHead() && !index.containsKey(op.after())) {
			return new ApplyResult.MissingDependency(op.after());
		}
		return new ApplyResult.Applied();
	}

	private ApplyResult checkDelete(Delete op) {
		// Only inserted elements are in the index, so a delete aimed at another delete's ID is a
		// missing dependency: there is no such element.
		Node node = index.get(op.target());
		if (node == null) {
			return new ApplyResult.MissingDependency(op.target());
		}
		// Already deleted: a re-delivery, or another replica's concurrent delete of the same element.
		return node.deleted ? new ApplyResult.AlreadyDeleted() : new ApplyResult.Applied();
	}

	/** Links a checked, new insert into the list. Always succeeds: {@link #check} said Applied. */
	private void integrate(Insert op) {
		Node parent = op.after().isHead() ? head : index.get(op.after());

		// The integration rule: walk past every element with a larger ID than the new one, and
		// insert before the first smaller one (or at the end). A larger sibling, with its whole
		// subtree, belongs before us; its descendants all have even larger IDs (I2), so the walk
		// skips exactly that subtree. The first element after the parent's subtree is a smaller
		// sibling of one of our ancestors, and therefore smaller than us, so the walk stops there.
		Node prev = parent;
		while (prev.next != null && prev.next.id.compareTo(op.id()) > 0) {
			prev = prev.next;
		}

		Node node = new Node(op.id(), op.after(), op.codePoint());
		node.next = prev.next;
		prev.next = node;
		index.put(op.id(), node);
		visibleLength++;
		advanceClock(op.id());
	}

	/** Lamport receive rule: never go backwards, and never fall behind an op we accepted (I5). */
	private void advanceClock(OpId id) {
		clock = Math.max(clock, id.lamport());
	}

	/** The visible text: every non-deleted element, in list order. */
	public String text() {
		StringBuilder sb = new StringBuilder(visibleLength);
		for (Node n = head.next; n != null; n = n.next) {
			if (!n.deleted) {
				sb.appendCodePoint(n.codePoint);
			}
		}
		return sb.toString();
	}

	/** Number of visible elements (code points, D-023), not UTF-16 units: "😀" has length 1 here. */
	public int visibleLength() {
		return visibleLength;
	}

	/**
	 * The ID of the element at visible position {@code index} (0-based), skipping tombstones.
	 * O(n): walks the list. Only local edits need it (increment 3); the server never does.
	 *
	 * @throws IndexOutOfBoundsException unless {@code 0 <= index < visibleLength()}
	 */
	OpId visibleIdAt(int index) {
		Objects.checkIndex(index, visibleLength);
		int seen = 0;
		for (Node n = head.next; n != null; n = n.next) {
			if (!n.deleted) {
				if (seen == index) {
					return n.id;
				}
				seen++;
			}
		}
		throw new IllegalStateException("visibleLength is " + visibleLength + " but only " + seen + " visible nodes exist");
	}

	/** The largest Lamport value this replica has accepted; 0 when nothing has been applied. */
	public long clock() {
		return clock;
	}

	/**
	 * The full internal state in list order, tombstones included. Two replicas have converged when
	 * these lists are equal, which is stronger than equal text: equal text can hide tombstones
	 * that sit in different places. Package-private: for tests.
	 */
	List<Element> elements() {
		List<Element> out = new ArrayList<>(index.size());
		for (Node n = head.next; n != null; n = n.next) {
			out.add(new Element(n.id, n.after, n.codePoint, n.deleted));
		}
		return out;
	}

	/** An immutable snapshot of one element, for {@link #elements()}. */
	record Element(OpId id, OpId after, int codePoint, boolean deleted) {
	}

	/**
	 * One element in the list. {@code static}: holds no reference to its RgaDocument.
	 * Not {@code java.util.LinkedList}, which never exposes its nodes, so "insert right after the
	 * node for element X" would need an O(n) search.
	 */
	private static final class Node {
		final OpId id;
		final OpId after; // kept to tell a re-delivery from a reused ID
		final int codePoint;
		boolean deleted;
		Node next;

		Node(OpId id, OpId after, int codePoint) {
			this.id = id;
			this.after = after;
			this.codePoint = codePoint;
		}
	}
}
