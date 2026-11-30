package io.github.impranav14.collab.crdt;

import java.util.Comparator;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The identity of one operation. For an insert it is also the identity of the element (character)
 * the insert creates (D-021).
 *
 * <p>Uniqueness comes from the pair: a replica increments its Lamport clock for every op it
 * generates, so it never issues the same {@code lamport} twice, and no two live replicas share a
 * {@code replicaId} (assumption A-1, guaranteed by the caller). The Lamport value alone is not
 * unique: {@code (3, "alice")} and {@code (3, "bob")} are different ops.
 *
 * <p>{@link #ORDER} is the total order used by RGA's integration rule: Lamport value first, then
 * replica ID as the tie-breaker. {@code String.compareTo} compares UTF-16 code units, exactly like
 * JavaScript's {@code <} on strings, and replica IDs are ASCII, so a JS replica orders IDs
 * identically (D-026). A {@code UUID} would not: Java compares UUIDs as signed numbers.
 *
 * <p>{@link #HEAD} is the virtual element at the start of every document; inserting "after HEAD"
 * means inserting at the very beginning. It is the only OpId with Lamport value 0.
 *
 * @param lamport   0 only for {@link #HEAD}; otherwise 1..{@link #MAX_LAMPORT}
 * @param replicaId "" only for {@link #HEAD}; otherwise 1-64 characters from [A-Za-z0-9_-]
 */
public record OpId(long lamport, String replicaId) implements Comparable<OpId> {

	/**
	 * 2^53 - 1, the largest integer a JavaScript number holds exactly. A larger value would be
	 * rounded by a JS replica and compare differently there than here, so replicas would diverge.
	 * It also stops a client from pushing every replica's clock to {@code Long.MAX_VALUE}, where
	 * the next {@code clock + 1} would overflow.
	 */
	public static final long MAX_LAMPORT = (1L << 53) - 1;

	/** The start of the document. Smaller than every real OpId under {@link #ORDER}. */
	public static final OpId HEAD = new OpId(0, "");

	/** Lamport value first; replica ID breaks ties. Consistent with {@code equals}. */
	public static final Comparator<OpId> ORDER =
		Comparator.comparingLong(OpId::lamport).thenComparing(OpId::replicaId);

	private static final Pattern REPLICA_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

	// Compact constructor: an OpId that breaks these rules cannot exist, so no other code has to
	// re-check them. Lamport 0 is reserved for HEAD; every real op has lamport >= 1.
	public OpId {
		Objects.requireNonNull(replicaId, "replicaId");
		if (lamport == 0) {
			if (!replicaId.isEmpty()) {
				throw new IllegalArgumentException("lamport 0 is reserved for HEAD, got replicaId '" + replicaId + "'");
			}
		} else {
			if (lamport < 0 || lamport > MAX_LAMPORT) {
				throw new IllegalArgumentException("lamport must be 1.." + MAX_LAMPORT + ", was " + lamport);
			}
			if (!isValidReplicaId(replicaId)) {
				throw new IllegalArgumentException("replicaId must match " + REPLICA_ID + ", was '" + replicaId + "'");
			}
		}
	}

	/** True if {@code s} is a valid replica ID for a real (non-HEAD) op: 1-64 of [A-Za-z0-9_-]. */
	public static boolean isValidReplicaId(String s) {
		return s != null && REPLICA_ID.matcher(s).matches();
	}

	public boolean isHead() {
		return lamport == 0;
	}

	@Override
	public int compareTo(OpId other) {
		return ORDER.compare(this, other);
	}

	@Override
	public String toString() {
		return isHead() ? "HEAD" : "(" + lamport + "," + replicaId + ")";
	}
}
