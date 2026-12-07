package io.github.impranav14.collab.presence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.impranav14.collab.presence.PresenceMessages.Anchor;
import io.github.impranav14.collab.presence.PresenceMessages.Bias;
import io.github.impranav14.collab.presence.PresenceMessages.Left;
import io.github.impranav14.collab.presence.PresenceMessages.PresenceEvent;
import io.github.impranav14.collab.presence.PresenceMessages.PresenceSnapshot;
import io.github.impranav14.collab.presence.PresenceMessages.PresenceUpdate;
import io.github.impranav14.collab.presence.PresenceMessages.Selection;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import io.github.impranav14.collab.realtime.OpIdMessage;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The presence contract's validation and JSON shapes (docs/PRESENCE.md §1–3). No Spring. */
class PresenceMessagesTests {

	private static final JsonMapper json = JsonMapper.builder().build();
	private static final Anchor START = new Anchor(null, Bias.AFTER);
	private static final Anchor AFTER_A1 = new Anchor(new OpIdMessage(1, "a"), Bias.AFTER);

	private static PresenceUpdate update(Long version, String name, Anchor caret, Selection selection) {
		return new PresenceUpdate(version, name, caret, selection);
	}

	@Test
	void aTypicalUpdateIsValid() {
		var selection = new Selection(new Anchor(new OpIdMessage(1, "a"), Bias.BEFORE), AFTER_A1);
		assertThatCode(() -> update(0L, "Alice", START, null).validate()).doesNotThrowAnyException();
		assertThatCode(() -> update(PresenceMessages.MAX_VERSION, "Ünïcødé 😀", AFTER_A1, selection).validate())
			.doesNotThrowAnyException();
	}

	@Test
	void versionMustBePresentAndExactInJavaScript() {
		assertThatThrownBy(() -> update(null, "A", START, null).validate()).hasMessageContaining("version");
		assertThatThrownBy(() -> update(-1L, "A", START, null).validate()).hasMessageContaining("version");
		assertThatThrownBy(() -> update(PresenceMessages.MAX_VERSION + 1, "A", START, null).validate())
			.hasMessageContaining("version");
	}

	@ParameterizedTest(name = "name = \"{0}\"")
	@ValueSource(strings = {"", "   ", "tab\there", "nul\u0000", "lone\ud800surrogate"})
	void badNamesAreRefused(String name) {
		assertThatThrownBy(() -> update(1L, name, START, null).validate()).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void nameLengthCountsCodePoints() {
		assertThatCode(() -> update(1L, "😀".repeat(40), START, null).validate()).doesNotThrowAnyException();
		assertThatThrownBy(() -> update(1L, "x".repeat(41), START, null).validate()).hasMessageContaining("longer");
		assertThatThrownBy(() -> update(1L, null, START, null).validate()).hasMessageContaining("name");
	}

	@Test
	void anchorsFollowTheOpIdRulesAndOnlyAfterMayNameTheStart() {
		assertThatThrownBy(() -> update(1L, "A", null, null).validate()).hasMessageContaining("caret");
		assertThatThrownBy(() -> update(1L, "A", new Anchor(null, Bias.BEFORE), null).validate())
			.hasMessageContaining("start of the document");
		assertThatThrownBy(() -> update(1L, "A", new Anchor(new OpIdMessage(1, "a"), null), null).validate())
			.hasMessageContaining("bias");
		assertThatThrownBy(() -> update(1L, "A", new Anchor(new OpIdMessage(0, "a"), Bias.AFTER), null).validate())
			.hasMessageContaining("lamport");
		assertThatThrownBy(() -> update(1L, "A", new Anchor(new OpIdMessage(1, "a b"), Bias.AFTER), null).validate())
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> update(1L, "A", START, new Selection(null, AFTER_A1)).validate())
			.hasMessageContaining("selection");
	}

	@Test
	void eventsCarryTheirTypeAndNeverTheServerSideFields() {
		var stored = new StoredPresence("a", "session-1", "instance-1", 7, "Alice", AFTER_A1, null);
		JsonNode update = json.valueToTree((PresenceEvent) stored.toEvent());
		assertThat(update.get("type").asString()).isEqualTo("update");
		assertThat(update.get("replicaId").asString()).isEqualTo("a");
		assertThat(update.get("version").asLong()).isEqualTo(7);
		assertThat(update.get("caret").get("bias").asString()).isEqualTo("after");
		assertThat(update.has("sessionId")).isFalse();
		assertThat(update.has("instanceId")).isFalse();
		assertThat(update.has("selection")).as("null selection left out").isFalse();

		JsonNode lapsed = json.valueToTree(new Left("a", null));
		assertThat(lapsed.get("type").asString()).isEqualTo("left");
		assertThat(lapsed.has("version")).as("a lapsed lease has no version").isFalse();
		assertThat(json.valueToTree(new Left("a", 7L)).get("version").asLong()).isEqualTo(7);
	}

	@Test
	void theSnapshotListsUpdatesInTheEventShape() {
		var stored = new StoredPresence("a", "s", "i", 1, "Alice", START, null);
		JsonNode snapshot = json.valueToTree(new PresenceSnapshot(UUID.randomUUID(), List.of(stored.toEvent())));
		assertThat(snapshot.get("participants").get(0).get("type").asString()).isEqualTo("update");
		assertThat(snapshot.get("participants").get(0).get("caret").get("id").isNull()).isTrue();
	}

	@Test
	void storedStateRoundTripsThroughJson() {
		var selection = new Selection(new Anchor(new OpIdMessage(3, "b"), Bias.BEFORE), AFTER_A1);
		var stored = new StoredPresence("a", "s", "i", 9, "Alice", AFTER_A1, selection);
		assertThat(json.readValue(json.writeValueAsString(stored), StoredPresence.class)).isEqualTo(stored);
	}

	@Test
	void anUpdateIsReadFromTheBrowsersJson() {
		String browser = """
			{"version": 8, "name": "Alice",
			 "caret": {"id": {"lamport": 11, "replica": "a"}, "bias": "after"},
			 "selection": {"start": {"id": {"lamport": 7, "replica": "a"}, "bias": "before"},
			               "end": {"id": {"lamport": 11, "replica": "a"}, "bias": "after"}}}""";
		PresenceUpdate parsed = json.readValue(browser, PresenceUpdate.class);
		assertThat(parsed.selection().start()).isEqualTo(new Anchor(new OpIdMessage(7, "a"), Bias.BEFORE));
		assertThatCode(parsed::validate).doesNotThrowAnyException();
	}
}
