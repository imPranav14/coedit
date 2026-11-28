package io.github.impranav14.collab.document;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code PATCH /api/documents/{id}}: the new title plus the version the client last saw
 * (D-017).
 *
 * <p>{@code version} is a boxed {@code Long} on purpose: a missing field arrives as null, and
 * {@code @NotNull} answers with a field-level 400 ("version: must not be null"). With a
 * primitive {@code long}, Jackson 3 also rejects it (FAIL_ON_NULL_FOR_PRIMITIVES is on by
 * default), but only as an opaque "Failed to read request"; and if that setting were ever
 * turned off, as in Jackson 2, the missing field would silently become 0 and rename any
 * document still at version 0 (checked in Entry 023). Boxed, correctness doesn't hang on it.
 */
record RenameDocumentRequest(
	@NotBlank
	@Size(max = Document.MAX_TITLE_LENGTH)
	@Pattern(regexp = Document.TITLE_PATTERN, message = "must not contain control characters")
	String title,

	@NotNull
	@PositiveOrZero
	Long version) {
}
