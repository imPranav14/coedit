package io.github.impranav14.collab.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import io.github.impranav14.collab.CollabEditorApplication;
import io.github.impranav14.collab.crdt.CrdtInternals;
import io.github.impranav14.collab.crdt.LocalReplica;
import io.github.impranav14.collab.crdt.Operation;
import io.github.impranav14.collab.crdt.RgaDocument;
import io.github.impranav14.collab.document.SubmitResult.Committed;
import io.github.impranav14.collab.document.SubmitResult.Duplicate;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The recovery claim, end to end (D-034): committed ops survive the application stopping.
 *
 * <p>Plain JUnit, not a Spring test: it starts the real application itself, twice, against one
 * PostgreSQL container of its own. Closing the first application context throws away everything in
 * memory (the cached replicas); the second has only the database to go on.
 *
 * <p>Not covered: a crash in the middle of COMMIT (PostgreSQL's write-ahead log guarantees that,
 * and we do not test PostgreSQL), and killing the JVM with {@code kill -9} (the context is closed
 * cleanly here; for what is in memory, the effect is the same: it is gone).
 */
class RestartRecoveryTests {

	@Test
	void committedOpsSurviveAFullRestart() {
		try (var postgres = new PostgreSQLContainer("postgres:18.7-alpine")) {
			postgres.start();

			UUID doc;
			DocumentEditor.Content before;
			List<?> elementsBefore;
			long clockBefore;
			Operation lastOp;
			LocalReplica alice;

			// --- first run: three users edit, then the application stops ---------------------
			try (ConfigurableApplicationContext first = start(postgres)) {
				doc = first.getBean(DocumentService.class).create("survives restarts").id();
				DocumentEditor editor = first.getBean(DocumentEditor.class);

				var users = List.of(new LocalReplica("alice"), new LocalReplica("bob"), new LocalReplica("carol"));
				List<Operation> committed = editTogether(editor, doc, users, 300, new Random(7));
				lastOp = committed.getLast();
				alice = users.getFirst();

				before = editor.content(doc);
				RgaDocument live = replica(first, doc);
				elementsBefore = CrdtInternals.elements(live);
				clockBefore = live.clock();
				assertThat(before.lastSeq()).isEqualTo(committed.size());
			}

			// --- second run: a new process, nothing in memory ----------------------------------
			try (ConfigurableApplicationContext second = start(postgres)) {
				assertThat(second.getBean(OpenDocuments.class).size()).as("memory starts empty").isZero();
				DocumentEditor editor = second.getBean(DocumentEditor.class);

				assertThat(editor.content(doc)).as("text and seq rebuilt from the log").isEqualTo(before);
				RgaDocument rebuilt = replica(second, doc);
				assertThat(CrdtInternals.elements(rebuilt)).as("structure, tombstones included").isEqualTo(elementsBefore);
				assertThat(rebuilt.clock()).isEqualTo(clockBefore);

				// A client whose last reply was lost resends: recognised from the log.
				assertThat(editor.submit(doc, lastOp)).isEqualTo(new Duplicate(before.lastSeq()));
				// Editing continues where it stopped: the next op gets the next seq.
				assertThat(editor.submit(doc, alice.insert(0, '!'))).isEqualTo(new Committed(before.lastSeq() + 1));
			}
		}
	}

	/**
	 * The real application, on a random port, pointed at the given database. Passed as command-line
	 * arguments, which outrank application.properties. Not via {@code builder.properties(...)}: those
	 * are <em>default</em> properties, the lowest precedence, so application.properties' datasource
	 * URL won and the first version of this test connected to the Compose database on 5434.
	 */
	private static ConfigurableApplicationContext start(PostgreSQLContainer postgres) {
		return new SpringApplicationBuilder(CollabEditorApplication.class).run(
			"--spring.datasource.url=" + postgres.getJdbcUrl(),
			"--spring.datasource.username=" + postgres.getUsername(),
			"--spring.datasource.password=" + postgres.getPassword(),
			"--server.port=0");
	}

	/**
	 * Users edit their own replicas and submit every op at once. Now and then a user catches up on
	 * everything committed so far, in seq order (a valid dependency order), so later ops build on
	 * other users' text and concurrent edits happen between catch-ups. Every op must be committed.
	 */
	private static List<Operation> editTogether(DocumentEditor editor, UUID doc, List<LocalReplica> users, int ops,
		Random random) {
		List<Operation> committed = new ArrayList<>();
		int[] caughtUpTo = new int[users.size()];
		while (committed.size() < ops) {
			int u = random.nextInt(users.size());
			LocalReplica user = users.get(u);
			if (random.nextInt(5) == 0) {
				for (; caughtUpTo[u] < committed.size(); caughtUpTo[u]++) {
					user.apply(committed.get(caughtUpTo[u])); // its own ops come back as Duplicate
				}
				continue;
			}
			Operation op = user.visibleLength() > 0 && random.nextInt(4) == 0
				? user.delete(random.nextInt(user.visibleLength()))
				: user.insert(random.nextInt(user.visibleLength() + 1), "ab 😀".codePointAt(random.nextInt(3)));
			assertThat(editor.submit(doc, op)).as("submitting %s", op).isInstanceOf(Committed.class);
			committed.add(op);
		}
		return committed;
	}

	private static RgaDocument replica(ConfigurableApplicationContext context, UUID doc) {
		OpenDocuments.Holder holder = context.getBean(OpenDocuments.class).holder(doc);
		synchronized (holder) {
			return holder.replica;
		}
	}
}
