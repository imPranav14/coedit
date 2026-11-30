package io.github.impranav14.collab.crdt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The expected state of a replica, computed a second, independent way: straight from the
 * definition of RGA order (invariant I3), with no linked list and no skip loop.
 *
 * <p>Build the tree "element → the elements inserted directly after it" from a <em>set</em> of
 * operations, then walk it depth-first from HEAD, visiting children largest ID first. A delete only
 * marks its target. Because the input is a set, the result cannot depend on arrival order. That is
 * the point: {@code RgaDocument} must produce the same thing however its ops arrived.
 *
 * <p>Shared with the engine: {@link OpId}'s ordering. A change to that ordering would change both
 * sides equally, so these tests cannot catch it. {@code OpIdTests} pins the ordering instead.
 */
final class TreeOracle {

	private TreeOracle() {
	}

	/**
	 * @param ops a set of operations closed under dependencies (every parent and delete target is
	 *            in the set); duplicates are allowed and ignored
	 */
	static List<RgaDocument.Element> expected(Collection<? extends Operation> ops) {
		Map<OpId, Insert> inserts = new HashMap<>();
		Map<OpId, List<Insert>> children = new HashMap<>();
		Set<OpId> deleted = new HashSet<>();

		for (Operation op : new LinkedHashSet<>(ops)) {
			switch (op) {
				case Insert insert -> {
					Insert previous = inserts.putIfAbsent(insert.id(), insert);
					if (previous != null) {
						throw new IllegalArgumentException("two different inserts with id " + insert.id());
					}
					children.computeIfAbsent(insert.after(), _ -> new ArrayList<>()).add(insert);
				}
				case Delete delete -> deleted.add(delete.target());
			}
		}
		for (Insert insert : inserts.values()) {
			if (!insert.after().isHead() && !inserts.containsKey(insert.after())) {
				throw new IllegalArgumentException("op set is missing the parent of " + insert);
			}
		}
		for (OpId target : deleted) {
			if (!inserts.containsKey(target)) {
				throw new IllegalArgumentException("op set is missing the delete target " + target);
			}
		}

		// Pre-order depth-first walk with an explicit stack (typed runs are long chains, so recursion
		// depth would equal the run length). Children are pushed smallest first so the largest is
		// popped, and visited, first.
		List<RgaDocument.Element> out = new ArrayList<>(inserts.size());
		Deque<Insert> stack = new ArrayDeque<>();
		pushChildren(stack, children.get(OpId.HEAD));
		while (!stack.isEmpty()) {
			Insert insert = stack.pop();
			out.add(new RgaDocument.Element(insert.id(), insert.after(), insert.codePoint(), deleted.contains(insert.id())));
			pushChildren(stack, children.get(insert.id()));
		}
		return out;
	}

	private static void pushChildren(Deque<Insert> stack, List<Insert> kids) {
		if (kids == null) {
			return;
		}
		kids.stream().sorted(Comparator.comparing(Insert::id)).forEach(stack::push);
	}

	/** The visible text of an element list. */
	static String text(List<RgaDocument.Element> elements) {
		StringBuilder sb = new StringBuilder();
		for (RgaDocument.Element e : elements) {
			if (!e.deleted()) {
				sb.appendCodePoint(e.codePoint());
			}
		}
		return sb.toString();
	}
}
