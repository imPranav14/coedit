package io.github.impranav14.collab.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.crdt.Insert;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.document.CommittedData;
import io.github.impranav14.collab.document.DocumentEditor;
import io.github.impranav14.collab.document.SubmitResult;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpsPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * {@code GET /api/documents/{id}/ops} over real HTTP: paging, defaults, the shared op format,
 * and errors.
 */
@IntegrationTest
class OpsHistoryTests {

	@Autowired
	private RestTestClient client;

	@Autowired
	private DocumentEditor editor;

	@Autowired
	private JdbcClient jdbc;

	private UUID doc;
	private List<Insert> typed;

	/** A document with 25 committed ops: "abcdefghijklmnopqrstuvwxy" typed by one user. */
	@BeforeEach
	void documentWith25Ops() {
		doc = jdbc.sql("INSERT INTO documents (title) VALUES ('history') RETURNING id").query(UUID.class).single();
		typed = new LocalReplica("writer").insertText(0, "abcdefghijklmnopqrstuvwxy");
		for (Insert op : typed) {
			assertThat(editor.submit(doc, op)).isInstanceOf(SubmitResult.Committed.class);
		}
	}

	@AfterEach
	void cleanUp() {
		CommittedData.deleteAll(jdbc);
	}

	@Test
	void pagesThroughTheWholeLogInSeqOrder() {
		assertThat(page(0, 10)).isEqualTo(expectedPage(1, 10));
		assertThat(page(10, 10)).isEqualTo(expectedPage(11, 20));
		assertThat(page(20, 10)).as("a short last page").isEqualTo(expectedPage(21, 25));
		assertThat(page(25, 10)).as("caught up: empty").isEqualTo(new OpsPage(doc, List.of(), 25));
		assertThat(page(99, 10)).as("ahead of the log: empty, not an error").isEqualTo(new OpsPage(doc, List.of(), 25));
	}

	@Test
	void withoutParametersItReturnsUpTo1000OpsFromTheStart() {
		OpsPage all = client.get().uri("/api/documents/" + doc + "/ops").exchange()
			.expectStatus().isOk()
			.expectBody(OpsPage.class).returnResult().getResponseBody();
		assertThat(all).isEqualTo(expectedPage(1, 25));
	}

	@Test
	void entriesHaveExactlyTheBroadcastShape() {
		client.get().uri("/api/documents/" + doc + "/ops?afterSeq=0&limit=2").exchange()
			.expectStatus().isOk()
			.expectBody().json("""
				{"documentId":"%s","lastSeq":25,"ops":[
				  {"seq":1,"op":{"type":"insert","id":{"lamport":1,"replica":"writer"},"after":null,"codePoint":97}},
				  {"seq":2,"op":{"type":"insert","id":{"lamport":2,"replica":"writer"},
				                 "after":{"lamport":1,"replica":"writer"},"codePoint":98}}]}""".formatted(doc));
	}

	@ParameterizedTest
	@ValueSource(strings = {"afterSeq=-1", "limit=0", "limit=1001", "limit=lots", "afterSeq=x"})
	void badParametersAreRejectedWith400(String query) {
		client.get().uri("/api/documents/" + doc + "/ops?" + query).exchange()
			.expectStatus().isBadRequest()
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON);
	}

	@Test
	void anUnknownDocumentIs404() {
		client.get().uri("/api/documents/" + UUID.randomUUID() + "/ops").exchange()
			.expectStatus().isNotFound()
			.expectBody().jsonPath("$.title").isEqualTo("Document not found");
	}

	@Test
	void aGapInTheLogIsAServerErrorNotAShortPage() {
		// Damage the log behind the app's back: delete seq 25, the newest op. No op refers to it,
		// so the self-FK allows the delete, while last_seq still says 25. A page after 20 then
		// holds 21..24 but should reach 25: refused as corrupt, not served as complete.
		jdbc.sql("DELETE FROM document_ops WHERE document_id = :doc AND seq = 25").param("doc", doc).update();

		client.get().uri("/api/documents/" + doc + "/ops?afterSeq=20").exchange()
			.expectStatus().is5xxServerError();
	}

	private OpsPage page(long afterSeq, int limit) {
		return client.get().uri("/api/documents/" + doc + "/ops?afterSeq=" + afterSeq + "&limit=" + limit).exchange()
			.expectStatus().isOk()
			.expectBody(OpsPage.class).returnResult().getResponseBody();
	}

	private OpsPage expectedPage(long fromSeq, long toSeq) {
		List<Broadcast> entries = LongStream.rangeClosed(fromSeq, toSeq)
			.mapToObj(seq -> new Broadcast(seq, OpMessage.from(typed.get((int) seq - 1))))
			.toList();
		return new OpsPage(doc, entries, 25);
	}
}
