package io.github.impranav14.collab.crdt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Arrival orders for convergence tests, and the caller's side of D-022 (hold and retry).
 *
 * <p>An op <em>depends on</em> the element it names: an insert on its {@code after}, a delete on its
 * {@code target}. The engine needs nothing else to apply an op, so any order in which every op
 * arrives after the insert it depends on is one the engine must accept directly (assumption A-2).
 */
final class DeliveryOrders {

	/** Enumerating more orders than this is a mistake in the test, not a bigger test. */
	private static final int MAX_ORDERS = 200_000;

	private DeliveryOrders() {
	}

	/** The element an op needs before it can apply, or empty if it needs only HEAD. */
	static Optional<OpId> dependency(Operation op) {
		OpId needed = switch (op) {
			case Insert insert -> insert.after();
			case Delete delete -> delete.target();
		};
		return needed.isHead() ? Optional.empty() : Optional.of(needed);
	}

	/** Every order of {@code ops} in which each op comes after the insert it depends on. */
	static List<List<Operation>> topologicalOrders(List<Operation> ops) {
		Set<OpId> insertIds = new HashSet<>();
		for (Operation op : ops) {
			if (op instanceof Insert insert) {
				insertIds.add(insert.id());
			}
		}
		for (Operation op : ops) {
			dependency(op).filter(id -> !insertIds.contains(id)).ifPresent(id -> {
				throw new IllegalArgumentException(op + " depends on " + id + ", which is not in the scenario");
			});
		}
		List<List<Operation>> out = new ArrayList<>();
		extend(new ArrayList<>(ops), new HashSet<>(), new ArrayList<>(), out);
		return out;
	}

	/** Backtracking: try every op whose dependency is already placed as the next one. */
	private static void extend(List<Operation> remaining, Set<OpId> placed, List<Operation> prefix,
		List<List<Operation>> out) {
		if (remaining.isEmpty()) {
			if (out.size() >= MAX_ORDERS) {
				throw new IllegalStateException("more than " + MAX_ORDERS + " orders; use a smaller scenario");
			}
			out.add(List.copyOf(prefix));
			return;
		}
		for (int i = 0; i < remaining.size(); i++) {
			Operation op = remaining.get(i);
			if (dependency(op).map(placed::contains).orElse(true)) {
				remaining.remove(i);
				prefix.add(op);
				boolean newlyPlaced = placed.add(op.id());
				extend(remaining, placed, prefix, out);
				if (newlyPlaced) {
					placed.remove(op.id());
				}
				prefix.removeLast();
				remaining.add(i, op);
			}
		}
	}

	/** Every order of {@code items}, dependencies ignored. n! of them, so keep n small. */
	static <T> List<List<T>> permutations(List<T> items) {
		if (items.size() > 8) {
			throw new IllegalArgumentException("8! = 40320 is the most this helper will produce");
		}
		List<List<T>> out = new ArrayList<>();
		permute(new ArrayList<>(items), 0, out);
		return out;
	}

	private static <T> void permute(List<T> items, int from, List<List<T>> out) {
		if (from == items.size()) {
			out.add(List.copyOf(items));
			return;
		}
		for (int i = from; i < items.size(); i++) {
			Collections.swap(items, from, i);
			permute(items, from + 1, out);
			Collections.swap(items, from, i);
		}
	}

	/**
	 * Delivers ops in the given arrival order, holding any that are rejected with
	 * {@link ApplyResult.MissingDependency} and retrying them whenever something new applies. This is
	 * the policy D-022 leaves to the caller; Phase 5 decides where the real one lives.
	 *
	 * @return the ops still held at the end (empty when every dependency eventually arrived)
	 * @throws AssertionError if an op is {@link ApplyResult.Invalid}
	 */
	static List<Operation> applyWithRetry(RgaDocument doc, List<Operation> arrivals) {
		List<Operation> held = new ArrayList<>();
		for (Operation arriving : arrivals) {
			held.add(arriving);
			boolean progress = true;
			while (progress) {
				progress = false;
				for (Iterator<Operation> it = held.iterator(); it.hasNext(); ) {
					Operation op = it.next();
					switch (doc.apply(op)) {
						case ApplyResult.MissingDependency _ -> {
							// keep holding it
						}
						case ApplyResult.Invalid invalid -> throw new AssertionError(op + " was invalid: " + invalid.reason());
						case ApplyResult.Applied _, ApplyResult.Duplicate _, ApplyResult.AlreadyDeleted _ -> {
							it.remove();
							progress = true;
						}
					}
				}
			}
		}
		return held;
	}
}
