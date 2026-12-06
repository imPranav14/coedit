package io.github.impranav14.collab.realtime;

import java.util.UUID;

import io.github.impranav14.collab.document.DocumentEditor;
import io.github.impranav14.collab.realtime.Messages.Broadcast;
import io.github.impranav14.collab.realtime.Messages.OpsPage;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Initial load and catch-up over HTTP (D-042): {@code GET /api/documents/{id}/ops?afterSeq=N&limit=L}.
 *
 * <p>A client opening a document <b>subscribes first</b> to {@code /topic/docs/{id}} and buffers,
 * <b>then</b> pages through this endpoint from {@code afterSeq=0}, then drains its buffer, skipping
 * every seq it already has. The other order (fetch, then subscribe) loses any op committed in
 * between. After a reconnect it calls this with {@code afterSeq} = the last seq it applied.
 *
 * <p>Lives in {@code realtime}, not in {@code DocumentController} as D-045 first said, so the op
 * JSON has exactly one definition ({@link OpMessage}) and dependencies stay one-way
 * (realtime → document). Errors use the app's problem+json handler: 400 for bad parameters, 404
 * for an unknown document, 500 for a corrupt log.
 */
@RestController
class OpsHistoryController {

	static final int MAX_LIMIT = 1000;

	private final DocumentEditor editor;

	OpsHistoryController(DocumentEditor editor) {
		this.editor = editor;
	}

	@GetMapping("/api/documents/{id}/ops")
	OpsPage ops(@PathVariable UUID id,
		@RequestParam(defaultValue = "0") @Min(0) long afterSeq,
		@RequestParam(defaultValue = "" + MAX_LIMIT) @Min(1) @Max(MAX_LIMIT) int limit) {
		DocumentEditor.LogPage page = editor.logAfter(id, afterSeq, limit);
		return new OpsPage(id,
			page.ops().stream().map(entry -> new Broadcast(entry.seq(), OpMessage.from(entry.op()))).toList(),
			page.lastSeq());
	}
}
