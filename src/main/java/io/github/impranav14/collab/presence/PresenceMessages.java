package io.github.impranav14.collab.presence;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.github.impranav14.collab.realtime.OpIdMessage;
import java.util.List;
import java.util.UUID;

/**
 * The presence part of the STOMP contract (Phase 6). {@code docs/PRESENCE.md} describes it as a whole.
 *
 * <p>Presence is never written to the operation log (D-005) and is never acknowledged: it is best
 * effort, and the next update or lease renewal replaces anything lost.
 */
public final class PresenceMessages {

	/** Longest display name, in code points (D-061). */
	static final int MAX_NAME_CODE_POINTS = 40;
	/** Versions are counters kept by the browser, so they must stay exact as JavaScript numbers. */
	static final long MAX_VERSION = (1L << 53) - 1;

	private PresenceMessages() {
	}

	/** Which side of its element an anchor sits on (D-060). */
	enum Bias {
		@JsonProperty("after") AFTER,
		@JsonProperty("before") BEFORE
	}

	/**
	 * A position in the text that survives concurrent edits: an element (character) of the CRDT plus
	 * a side (D-060). {@code {"id": {...}, "bias": "after"}} is "just after that character";
	 * {@code "before"} is "just before it". The start of the document is {@code {"id": null, "bias": "after"}}
	 * (after HEAD), written as null like every other reference to HEAD.
	 *
	 * <p>A deleted character still has a place in the sequence (its tombstone), so an anchor on it
	 * keeps resolving to where it was.
	 */
	record Anchor(OpIdMessage id, Bias bias) {

		void validate(String what) {
			if (bias == null) {
				throw new IllegalArgumentException(what + " has no bias");
			}
			if (id == null) {
				if (bias != Bias.AFTER) {
					throw new IllegalArgumentException(what + ": the start of the document is {\"id\": null, \"bias\": \"after\"}");
				}
				return;
			}
			id.toOpId(); // the same ID rules as ops: lamport 1..2^53-1, replica [A-Za-z0-9_-]{1,64}
		}
	}

	/**
	 * A non-empty selection. Its ends are anchored inward (D-060): {@code start} before the first
	 * selected character, {@code end} after the last, so text typed by others at either edge stays
	 * outside, and deleting selected text shrinks it.
	 */
	record Selection(Anchor start, Anchor end) {

		void validate() {
			if (start == null || end == null) {
				throw new IllegalArgumentException("a selection needs both start and end");
			}
			start.validate("selection start");
			end.validate("selection end");
		}
	}

	/**
	 * Client → server, {@code SEND /app/docs/{documentId}/presence}: this tab's current state.
	 *
	 * @param version   increases with every update the tab sends (also after a reconnect); receivers
	 *                  and Redis ignore anything not newer than what they have
	 * @param name      display name, 1–40 code points, no control characters; not verified (Phase 9)
	 * @param caret     where the caret is: after the character on its left (D-060)
	 * @param selection null when nothing is selected
	 */
	record PresenceUpdate(Long version, String name, Anchor caret, Selection selection) {

		/** @throws IllegalArgumentException with a message fit for a log line */
		void validate() {
			if (version == null || version < 0 || version > MAX_VERSION) {
				throw new IllegalArgumentException("version must be between 0 and 2^53-1");
			}
			validateName(name);
			if (caret == null) {
				throw new IllegalArgumentException("caret is required");
			}
			caret.validate("caret");
			if (selection != null) {
				selection.validate();
			}
		}
	}

	static void validateName(String name) {
		if (name == null || name.isBlank()) {
			throw new IllegalArgumentException("name is required");
		}
		if (name.codePointCount(0, name.length()) > MAX_NAME_CODE_POINTS) {
			throw new IllegalArgumentException("name is longer than " + MAX_NAME_CODE_POINTS + " characters");
		}
		boolean bad = name.codePoints().anyMatch(cp -> Character.getType(cp) == Character.CONTROL
			|| Character.getType(cp) == Character.SURROGATE); // a lone surrogate, e.g. from "\ud800" in JSON
		if (bad) {
			throw new IllegalArgumentException("name contains control characters or a lone surrogate");
		}
	}

	/**
	 * One participant as stored in Redis: the update plus who holds it. {@code sessionId} lets a late
	 * disconnect of an older connection leave a newer connection's entry alone; {@code instanceId}
	 * says which server instance renews it. Neither is sent to clients.
	 */
	record StoredPresence(String replicaId, String sessionId, String instanceId, long version, String name,
		Anchor caret, Selection selection) {

		static StoredPresence of(PresenceUpdate update, String replicaId, String sessionId, String instanceId) {
			return new StoredPresence(replicaId, sessionId, instanceId, update.version(), update.name(),
				update.caret(), update.selection());
		}

		Update toEvent() {
			return new Update(replicaId, version, name, caret, selection);
		}
	}

	/**
	 * Server → every subscriber of {@code /topic/docs/{documentId}/presence}. The JSON carries
	 * {@code "type": "update"} or {@code "type": "left"}.
	 */
	@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
	@JsonSubTypes({
		@JsonSubTypes.Type(value = Update.class, name = "update"),
		@JsonSubTypes.Type(value = Left.class, name = "left")
	})
	sealed interface PresenceEvent permits Update, Left {
	}

	/** A participant's current state; replaces any older one from the same replica. */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record Update(String replicaId, long version, String name, Anchor caret, Selection selection)
		implements PresenceEvent {
	}

	/**
	 * A participant left (clean disconnect) or its lease expired. {@code version} is the last
	 * version known for it, if any: a later update with a version not above it is stale.
	 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record Left(String replicaId, Long version) implements PresenceEvent {
	}

	/** Response of {@code GET /api/documents/{id}/presence}: everyone with a live lease. */
	record PresenceSnapshot(UUID documentId, List<Update> participants) {
	}
}
