package io.github.impranav14.collab.realtime;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;

/**
 * One CRDT operation on the wire. The {@code type} property says which kind:
 * <pre>
 * {"type": "insert", "id": {"lamport": 3, "replica": "k3F9"}, "after": null, "codePoint": 72}
 * {"type": "delete", "id": {"lamport": 4, "replica": "k3F9"}, "target": {"lamport": 3, "replica": "k3F9"}}
 * </pre>
 * {@code "after": null} means "at the start of the document".
 *
 * <p>Only a translation layer: these records carry the Jackson annotations so that the CRDT classes
 * stay free of them (the crdt package may depend on the JDK only, D-025). {@link #toOperation()}
 * builds the real op through its constructor, so a malformed message from a browser is refused by
 * exactly the rules every other op obeys.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
	@JsonSubTypes.Type(value = OpMessage.InsertMessage.class, name = "insert"),
	@JsonSubTypes.Type(value = OpMessage.DeleteMessage.class, name = "delete")
})
sealed interface OpMessage {

	/** The op's ID as sent, possibly null in a malformed message. */
	OpIdMessage id();

	/**
	 * The CRDT operation this message describes.
	 *
	 * @throws IllegalArgumentException if anything is missing or invalid
	 */
	Operation toOperation();

	static OpMessage from(Operation op) {
		return switch (op) {
			case Insert insert -> new InsertMessage(OpIdMessage.from(insert.id()),
				OpIdMessage.fromReference(insert.after()), insert.codePoint());
			case Delete delete -> new DeleteMessage(OpIdMessage.from(delete.id()), OpIdMessage.from(delete.target()));
		};
	}

	/**
	 * @param after     the element to insert after; null for the start of the document
	 * @param codePoint one Unicode scalar value; an Integer so that a missing value is detectable
	 */
	record InsertMessage(OpIdMessage id, OpIdMessage after, Integer codePoint) implements OpMessage {

		@Override
		public Operation toOperation() {
			if (id == null) {
				throw new IllegalArgumentException("insert has no id");
			}
			if (codePoint == null) {
				throw new IllegalArgumentException("insert has no codePoint");
			}
			OpId parent = after == null ? OpId.HEAD : after.toOpId();
			return new Insert(id.toOpId(), parent, codePoint);
		}
	}

	record DeleteMessage(OpIdMessage id, OpIdMessage target) implements OpMessage {

		@Override
		public Operation toOperation() {
			if (id == null) {
				throw new IllegalArgumentException("delete has no id");
			}
			if (target == null) {
				throw new IllegalArgumentException("delete has no target");
			}
			return new Delete(id.toOpId(), target.toOpId());
		}
	}
}
