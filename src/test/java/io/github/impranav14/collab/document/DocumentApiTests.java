package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import io.github.impranav14.collab.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * The documents API over real HTTP, against a real PostgreSQL 18.
 *
 * <p>Not {@code @Transactional}: each request runs on a Tomcat thread in its own transaction and
 * commits. That is what lets these tests see effects a single test transaction hides (updated_at
 * moving, two requests racing), and it is why {@link #deleteAllDocuments()} must clean up.
 */
@IntegrationTest
class DocumentApiTests {

	private static final String DOCUMENTS = "/api/documents";

	@Autowired
	private RestTestClient client;

	@Autowired
	private JdbcClient jdbc;

	/** Proves the cleanup below works: from the second test on, a missed cleanup fails here. */
	@BeforeEach
	void tableStartsEmpty() {
		assertThat(documentCount()).as("rows left behind by an earlier test").isZero();
	}

	@AfterEach
	void deleteAllDocuments() {
		CommittedData.deleteAll(jdbc); // ops first: since V2 they reference documents
	}

	// ---- create and get --------------------------------------------------------------------

	@Test
	void createReturns201WithLocationAndTheDocument() {
		var result = client.post().uri(DOCUMENTS)
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"title\":\"Design notes\"}")
			.exchange()
			.expectStatus().isCreated()
			.expectBody(DocumentResponse.class)
			.returnResult();
		DocumentResponse created = result.getResponseBody();
		URI location = result.getResponseHeaders().getLocation();

		assertThat(created.title()).isEqualTo("Design notes");
		assertThat(created.version()).isZero();
		assertThat(location).isNotNull();
		assertThat(location.getPath()).isEqualTo(DOCUMENTS + "/" + created.id());

		// Following the Location header returns the same document.
		client.get().uri(location).exchange()
			.expectStatus().isOk()
			.expectBody(DocumentResponse.class).isEqualTo(created);
	}

	@Test
	void timestampsAreIso8601UtcStrings() {
		DocumentResponse created = create("Design notes");

		client.get().uri(DOCUMENTS + "/" + created.id()).exchange()
			.expectBody()
			.jsonPath("$.createdAt").value(String.class,
				s -> assertThat(s).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z"));
	}

	@Test
	void getOfUnknownIdIsA404Problem() {
		UUID unknown = UUID.randomUUID();

		client.get().uri(DOCUMENTS + "/" + unknown).exchange()
			.expectStatus().isNotFound()
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
			.expectBody()
			.jsonPath("$.status").isEqualTo(404)
			.jsonPath("$.title").isEqualTo("Document not found")
			.jsonPath("$.instance").isEqualTo(DOCUMENTS + "/" + unknown);
	}

	@Test
	void malformedUuidInThePathIsA400() {
		client.get().uri(DOCUMENTS + "/not-a-uuid").exchange()
			.expectStatus().isBadRequest()
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
			// A Spring MVC exception, so this checks the handleExceptionInternal path.
			.expectBody().jsonPath("$.instance").isEqualTo(DOCUMENTS + "/not-a-uuid");
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {
		"{\"title\":\"\"}",
		"{\"title\":\"   \"}",
		"{\"title\":null}",
		"{}",
		"{\"title\":\"a\\u0000b\"}",       // NUL: Postgres text can't store it at all
		"{\"title\":\"line1\\nline2\"}",   // newline: no control characters in titles
	})
	void invalidTitleIsA400NamingTheField(String body) {
		client.post().uri(DOCUMENTS)
			.contentType(MediaType.APPLICATION_JSON)
			.body(body)
			.exchange()
			.expectStatus().isBadRequest()
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
			.expectBody()
			.jsonPath("$.errors[0].field").isEqualTo("title");

		assertThat(documentCount()).as("nothing stored").isZero();
	}

	@Test
	void titleLengthIsMeasuredInUtf16CodeUnits() {
		// "😀" is one character to Postgres but two UTF-16 code units to Java's @Size, so Java is
		// the stricter check: 100 emoji (200 units) pass, 101 emoji (202 units) are rejected,
		// although the database alone would accept 101 characters (Entry 017).
		assertThat(create("😀".repeat(100)).title()).hasSize(200);

		client.post().uri(DOCUMENTS)
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"title\":\"" + "😀".repeat(101) + "\"}")
			.exchange()
			.expectStatus().isBadRequest();
	}

	@Test
	void titleOf201AsciiCharactersIsA400() {
		client.post().uri(DOCUMENTS)
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"title\":\"" + "a".repeat(201) + "\"}")
			.exchange()
			.expectStatus().isBadRequest()
			.expectBody().jsonPath("$.errors[0].field").isEqualTo("title");
	}

	@Test
	void malformedJsonIsA400() {
		client.post().uri(DOCUMENTS)
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"title\":")
			.exchange()
			.expectStatus().isBadRequest()
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON);
	}

	// ---- list -----------------------------------------------------------------------------

	@Test
	void listReturnsNewestFirstAndRespectsTheLimit() {
		create("A");
		create("B");
		create("C");

		client.get().uri(DOCUMENTS + "?limit=2").exchange()
			.expectStatus().isOk()
			.expectBody()
			.jsonPath("$.length()").isEqualTo(2)
			.jsonPath("$[0].title").isEqualTo("C")
			.jsonPath("$[1].title").isEqualTo("B");

		// Without ?limit the default (20) applies.
		client.get().uri(DOCUMENTS).exchange()
			.expectBody().jsonPath("$.length()").isEqualTo(3);
	}

	@ParameterizedTest(name = "limit={0}")
	@ValueSource(strings = { "0", "101", "-1" })
	void limitOutsideOneToHundredIsA400(String limit) {
		client.get().uri(DOCUMENTS + "?limit=" + limit).exchange()
			.expectStatus().isBadRequest()
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
			.expectBody().jsonPath("$.errors[0].field").isEqualTo("limit");
	}

	@Test
	void nonNumericLimitIsA400() {
		client.get().uri(DOCUMENTS + "?limit=abc").exchange()
			.expectStatus().isBadRequest();
	}

	// ---- rename ---------------------------------------------------------------------------

	@Test
	void renameWithCurrentVersionReturnsTheRenamedDocument() {
		DocumentResponse doc = create("Design notes");

		DocumentResponse renamed = rename(doc.id(), "Design notes v2", 0)
			.expectStatus().isOk()
			.expectBody(DocumentResponse.class).returnResult().getResponseBody();

		assertThat(renamed.title()).isEqualTo("Design notes v2");
		assertThat(renamed.version()).isEqualTo(1);
		assertThat(renamed.createdAt()).isEqualTo(doc.createdAt());
		// Owed since Entry 019: create and rename are separate committed transactions here,
		// so now() differs and updated_at moves forward.
		assertThat(renamed.updatedAt()).isAfter(doc.createdAt());
	}

	@Test
	void renameWithStaleVersionIsA409WithBothVersions() {
		DocumentResponse doc = create("Design notes");
		rename(doc.id(), "Design notes v2", 0).expectStatus().isOk();

		rename(doc.id(), "Draft", 0)
			.expectStatus().isEqualTo(HttpStatus.CONFLICT)
			.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
			.expectBody()
			.jsonPath("$.status").isEqualTo(409)
			.jsonPath("$.expectedVersion").isEqualTo(0)
			.jsonPath("$.currentVersion").isEqualTo(1);
	}

	@Test
	void renameOfUnknownIdIsA404() {
		rename(UUID.randomUUID(), "Draft", 0).expectStatus().isNotFound();
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = { "{\"title\":\"Draft\"}", "{\"title\":\"Draft\",\"version\":-1}" })
	void renameWithMissingOrNegativeVersionIsA400(String body) {
		DocumentResponse doc = create("Design notes");

		client.patch().uri(DOCUMENTS + "/" + doc.id())
			.contentType(MediaType.APPLICATION_JSON)
			.body(body)
			.exchange()
			.expectStatus().isBadRequest()
			.expectBody().jsonPath("$.errors[0].field").isEqualTo("version");

		assertThat(get(doc.id()).title()).as("unchanged").isEqualTo("Design notes");
	}

	/**
	 * Alice and Bob rename the same document at the same moment, both holding version 0.
	 * Whatever the interleaving, exactly one must win (200) and the other must be told (409),
	 * and the stored title must be the winner's. Repeated to try many interleavings; passing
	 * does not prove every interleaving is safe, it only fails to find an unsafe one.
	 */
	@Test
	void concurrentRenamesWithTheSameVersionHaveExactlyOneWinner() throws Exception {
		try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
			for (int round = 0; round < 20; round++) {
				DocumentResponse doc = create("Round " + round);
				CountDownLatch start = new CountDownLatch(1);

				Future<HttpStatusCode> alice = pool.submit(racingRename(start, doc.id(), "Alice's title"));
				Future<HttpStatusCode> bob = pool.submit(racingRename(start, doc.id(), "Bob's title"));
				start.countDown(); // release both threads at once

				List<HttpStatusCode> statuses = new ArrayList<>(List.of(alice.get(), bob.get()));
				assertThat(statuses).as("round %d", round)
					.containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);

				String winner = statuses.get(0).equals(HttpStatus.OK) ? "Alice's title" : "Bob's title";
				DocumentResponse stored = get(doc.id());
				assertThat(stored.title()).as("round %d", round).isEqualTo(winner);
				assertThat(stored.version()).isEqualTo(1);
			}
		}
	}

	// ---- helpers --------------------------------------------------------------------------

	private Callable<HttpStatusCode> racingRename(CountDownLatch start, UUID id, String title) {
		return () -> {
			start.await();
			return rename(id, title, 0).expectBody(String.class).returnResult().getStatus();
		};
	}

	private DocumentResponse create(String title) {
		return client.post().uri(DOCUMENTS)
			.contentType(MediaType.APPLICATION_JSON)
			.body(new CreateDocumentRequest(title))
			.exchange()
			.expectStatus().isCreated()
			.expectBody(DocumentResponse.class).returnResult().getResponseBody();
	}

	private DocumentResponse get(UUID id) {
		return client.get().uri(DOCUMENTS + "/" + id).exchange()
			.expectStatus().isOk()
			.expectBody(DocumentResponse.class).returnResult().getResponseBody();
	}

	private RestTestClient.ResponseSpec rename(UUID id, String title, long version) {
		return client.patch().uri(DOCUMENTS + "/" + id)
			.contentType(MediaType.APPLICATION_JSON)
			.body(new RenameDocumentRequest(title, version))
			.exchange();
	}

	private long documentCount() {
		return jdbc.sql("SELECT count(*) FROM documents").query(Long.class).single();
	}

}
