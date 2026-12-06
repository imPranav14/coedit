package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import io.github.impranav14.collab.crdt.Delete;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.OpId;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.realtime.Messages.Ack;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpBatch;
import io.github.impranav14.collab.realtime.Messages.OpResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON contract of the STOMP messages, with a plain Jackson 3 mapper. JSON is compared as
 * trees, so property order does not matter. The real Spring converter path is tested over a live
 * STOMP connection in increment 3.
 */
class OpMessageTests {

	private static final JsonMapper json = JsonMapper.builder().build();

	private static final Insert H = new Insert(new OpId(1, "aliceTab"), OpId.HEAD, 'H');
	private static final Insert I = new Insert(new OpId(2, "aliceTab"), H.id(), 'i');
	private static final Delete DELETE_I = new Delete(new OpId(3, "bobTab"), I.id());

	@Test
	void anInsertAtTheStartIsWrittenWithAfterNull() {
		assertJsonEquals(OpMessage.from(H),
			"{\"type\":\"insert\",\"id\":{\"lamport\":1,\"replica\":\"aliceTab\"},\"after\":null,\"codePoint\":72}");
	}

	@Test
	void anInsertAfterAnElementAndADelete() {
		assertJsonEquals(OpMessage.from(I), """
			{"type":"insert","id":{"lamport":2,"replica":"aliceTab"},
			 "after":{"lamport":1,"replica":"aliceTab"},"codePoint":105}""");
		assertJsonEquals(OpMessage.from(DELETE_I), """
			{"type":"delete","id":{"lamport":3,"replica":"bobTab"},
			 "target":{"lamport":2,"replica":"aliceTab"}}""");
	}

	static Stream<Operation> operations() {
		return Stream.of(H, I, DELETE_I,
			new Insert(new OpId(5, "x"), H.id(), "😀".codePointAt(0)),              // outside the BMP: one code point
			new Insert(new OpId(OpId.MAX_LAMPORT, "y".repeat(64)), OpId.HEAD, 0),   // 2^53 - 1, longest replica ID
			new Insert(new OpId(9, "A-z_0"), H.id(), 0x10FFFF));
	}

	@ParameterizedTest
	@MethodSource("operations")
	void everyOpSurvivesTheTripThroughJson(Operation op) {
		String text = json.writeValueAsString(OpMessage.from(op));
		OpMessage back = json.readValue(text, OpMessage.class);
		assertThat(back.toOperation()).isEqualTo(op);
	}

	@Test
	void theLargestLamportValueIsAPlainJsonNumber() {
		// JavaScript reads numbers as doubles; 2^53 - 1 is the largest integer it holds exactly.
		String text = json.writeValueAsString(OpMessage.from(new Insert(new OpId(OpId.MAX_LAMPORT, "y"), OpId.HEAD, 'z')));
		assertThat(text).contains("\"lamport\":9007199254740991");
	}

	@Test
	void aBatchAsABrowserWouldSendIt() {
		OpBatch batch = json.readValue("""
			{"ops":[
			  {"type":"insert","id":{"lamport":1,"replica":"aliceTab"},"after":null,"codePoint":72},
			  {"type":"insert","id":{"lamport":2,"replica":"aliceTab"},"after":{"lamport":1,"replica":"aliceTab"},"codePoint":105}
			]}""", OpBatch.class);
		assertThat(batch.ops()).extracting(OpMessage::toOperation).containsExactly(H, I);
	}

	@Test
	void aBroadcastCarriesTheSeqAndTheOp() {
		assertJsonEquals(new Broadcast(17, OpMessage.from(DELETE_I)), """
			{"seq":17,"op":{"type":"delete","id":{"lamport":3,"replica":"bobTab"},
			                "target":{"lamport":2,"replica":"aliceTab"}}}""");
	}

	@Test
	void anAckLeavesOutAbsentFields() {
		UUID doc = UUID.fromString("01a22192-6601-76eb-a68a-a98e78a254f2");
		OpIdMessage id = OpIdMessage.from(I.id());
		var ack = new Ack(doc, List.of(
			OpResult.committed(id, 17),
			OpResult.duplicate(id, 17),
			OpResult.rejected(id, Messages.Reason.MISSING_DEPENDENCY, "(9,dave)"),
			OpResult.error(id, "database unavailable")));
		assertJsonEquals(ack, """
			{"documentId":"01a22192-6601-76eb-a68a-a98e78a254f2","results":[
			  {"opId":{"lamport":2,"replica":"aliceTab"},"status":"committed","seq":17},
			  {"opId":{"lamport":2,"replica":"aliceTab"},"status":"duplicate","seq":17},
			  {"opId":{"lamport":2,"replica":"aliceTab"},"status":"rejected","reason":"missing-dependency","detail":"(9,dave)"},
			  {"opId":{"lamport":2,"replica":"aliceTab"},"status":"error","detail":"database unavailable"}]}""");
	}

	// --- malformed messages --------------------------------------------------------------------

	/** Each parses as JSON but does not describe a valid op: toOperation must refuse it. */
	static Stream<Arguments> malformedOps() {
		return Stream.of(
			Arguments.of("insert without id", """
				{"type":"insert","after":null,"codePoint":72}""", "no id"),
			Arguments.of("insert without codePoint", """
				{"type":"insert","id":{"lamport":1,"replica":"a"},"after":null}""", "no codePoint"),
			Arguments.of("HEAD written as lamport 0", """
				{"type":"insert","id":{"lamport":2,"replica":"a"},"after":{"lamport":0,"replica":""},"codePoint":72}""",
				"lamport must be at least 1"),
			Arguments.of("id without replica", """
				{"type":"insert","id":{"lamport":1},"after":null,"codePoint":72}""", "no replica"),
			Arguments.of("replica with a space", """
				{"type":"insert","id":{"lamport":1,"replica":"a b"},"after":null,"codePoint":72}""", "replicaId must match"),
			Arguments.of("a lone surrogate", """
				{"type":"insert","id":{"lamport":1,"replica":"a"},"after":null,"codePoint":55296}""", "not a Unicode scalar value"),
			Arguments.of("insert not newer than its parent (I2)", """
				{"type":"insert","id":{"lamport":1,"replica":"b"},"after":{"lamport":1,"replica":"a"},"codePoint":72}""",
				"larger Lamport value"),
			Arguments.of("delete without target", """
				{"type":"delete","id":{"lamport":3,"replica":"a"}}""", "no target"),
			Arguments.of("Lamport value above 2^53 - 1", """
				{"type":"insert","id":{"lamport":9007199254740992,"replica":"a"},"after":null,"codePoint":72}""",
				"lamport must be"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("malformedOps")
	void aMalformedOpIsRefusedWithAReason(String name, String text, String reason) {
		OpMessage message = json.readValue(text, OpMessage.class);
		assertThatThrownBy(message::toOperation)
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining(reason);
	}

	@Test
	void anUnknownOrMissingTypeCannotBeParsedAtAll() {
		assertThatThrownBy(() -> json.readValue("""
			{"type":"update","id":{"lamport":1,"replica":"a"}}""", OpMessage.class))
			.isInstanceOf(JacksonException.class);
		assertThatThrownBy(() -> json.readValue("""
			{"id":{"lamport":1,"replica":"a"},"after":null,"codePoint":72}""", OpMessage.class))
			.isInstanceOf(JacksonException.class);
	}

	private static void assertJsonEquals(Object value, String expectedJson) {
		assertThat(json.readTree(json.writeValueAsString(value))).isEqualTo(json.readTree(expectedJson));
	}
}
