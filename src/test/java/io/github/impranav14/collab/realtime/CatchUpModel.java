package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.function.LongFunction;

import io.github.impranav14.collab.crdt.ApplyResult;
import io.github.impranav14.collab.crdt.RgaDocument;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpsPage;
import tools.jackson.databind.JsonNode;

/**
 * What a client does with committed ops, whether they arrive live or from a catch-up page (the
 * same {@code {seq, op}} shape). A Java model of the logic the browser gets in Phase 5b:
 * <ul>
 * <li>{@code seq == lastSeq + 1}: apply it, then any held ops that now follow;</li>
 * <li>{@code seq <= lastSeq}: already have it, ignore (seen both live and in a page);</li>
 * <li>{@code seq > lastSeq + 1}: something is missing, hold it until the gap is filled.</li>
 * </ul>
 * Its replica holds only committed ops, in seq order: the server-confirmed view.
 */
final class CatchUpModel {

	enum Outcome { APPLIED, IGNORED, HELD }

	private final RgaDocument replica = new RgaDocument();
	private final TreeMap<Long, Broadcast> held = new TreeMap<>();
	private final List<Long> applied = new ArrayList<>();
	private long lastSeq;

	Outcome accept(Broadcast entry) {
		if (entry.seq() <= lastSeq) {
			return Outcome.IGNORED;
		}
		if (entry.seq() > lastSeq + 1) {
			held.put(entry.seq(), entry);
			return Outcome.HELD;
		}
		apply(entry);
		while (!held.isEmpty() && held.firstKey() == lastSeq + 1) {
			apply(held.pollFirstEntry().getValue());
		}
		return Outcome.APPLIED;
	}

	private void apply(Broadcast entry) {
		ApplyResult result = replica.apply(entry.op().toOperation());
		assertThat(result).as("seq %d", entry.seq())
			.isInstanceOfAny(ApplyResult.Applied.class, ApplyResult.AlreadyDeleted.class);
		lastSeq = entry.seq();
		applied.add(entry.seq());
	}

	/** Pages through {@code afterSeq = lastSeq} until the server's lastSeq is reached. */
	void catchUp(LongFunction<OpsPage> fetchAfter) {
		while (true) {
			OpsPage page = fetchAfter.apply(lastSeq);
			page.ops().forEach(this::accept);
			if (page.ops().isEmpty() || lastSeq >= page.lastSeq()) {
				return;
			}
		}
	}

	/**
	 * Feeds every broadcast already received (no waiting: call a barrier such as
	 * {@link StompTestClient#sync} first) and returns how many were ignored as already applied.
	 */
	int drain(BlockingQueue<JsonNode> live) {
		int ignored = 0;
		for (JsonNode node = live.poll(); node != null; node = live.poll()) {
			if (accept(StompTestClient.toBroadcast(node)) == Outcome.IGNORED) {
				ignored++;
			}
		}
		return ignored;
	}

	List<Long> appliedSeqs() {
		return applied;
	}

	long lastSeq() {
		return lastSeq;
	}

	/** The seq this client is waiting for when it holds ops after a gap, or 0 if there is no gap. */
	long waitingFor() {
		return held.isEmpty() ? 0 : lastSeq + 1;
	}

	String text() {
		return replica.text();
	}
}
