package io.github.impranav14.collab.document;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/documents}. Jackson builds it from JSON; {@code @Valid} on the
 * controller parameter then checks these constraints, and any failure becomes a 400 before
 * the service is called.
 *
 * <p>{@code @NotBlank} rejects null, "" and whitespace-only. {@code @Size} counts UTF-16 code
 * units, so it is at least as strict as the database's character count (Entry 017).
 */
record CreateDocumentRequest(
	@NotBlank
	@Size(max = Document.MAX_TITLE_LENGTH)
	@Pattern(regexp = Document.TITLE_PATTERN, message = "must not contain control characters")
	String title) {
}
