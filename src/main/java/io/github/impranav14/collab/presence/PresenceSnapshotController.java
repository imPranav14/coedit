package io.github.impranav14.collab.presence;

import io.github.impranav14.collab.presence.PresenceMessages.PresenceSnapshot;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Who is in a document right now: {@code GET /api/documents/{id}/presence} (D-061).
 *
 * <p>A joining client <b>subscribes</b> to {@code /topic/docs/{id}/presence} first, then fetches this,
 * then applies what arrived meanwhile; per participant the higher version wins, so the order of the
 * two sources doesn't matter. Unlike op catch-up there is no barrier step: a presence update missed in
 * the gap is replaced by that participant's next update or the next renewal.
 *
 * <p>Read from Redis (the shared view; in Phase 7 it includes other instances' participants).
 * If Redis can't be reached: 503, and the client shows presence as unavailable. Editing doesn't
 * depend on this. The document's existence isn't checked (Phase 9): an unknown ID simply has nobody.
 */
@RestController
class PresenceSnapshotController {

	private static final Logger log = LoggerFactory.getLogger(PresenceSnapshotController.class);

	private final PresenceStore store;

	PresenceSnapshotController(PresenceStore store) {
		this.store = store;
	}

	@GetMapping("/api/documents/{id}/presence")
	PresenceSnapshot presence(@PathVariable UUID id) {
		return new PresenceSnapshot(id, store.participants(id).stream().map(StoredPresence::toEvent).toList());
	}

	/** Takes precedence over the app-wide handler (which would answer 500) for this controller only. */
	@ExceptionHandler(DataAccessException.class)
	ProblemDetail redisUnavailable(DataAccessException e, HttpServletRequest request) {
		log.warn("presence snapshot unavailable: {}", e.toString());
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
			"Presence is temporarily unavailable. Editing is not affected.");
		problem.setTitle("Presence unavailable");
		problem.setInstance(URI.create(request.getRequestURI()));
		return problem;
	}
}
