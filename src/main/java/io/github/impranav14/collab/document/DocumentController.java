package io.github.impranav14.collab.document;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * HTTP transport for document metadata (D-020). This class only translates: JSON to DTOs,
 * DTOs to service calls, results to DTOs and status codes. Errors are thrown, not caught here;
 * {@code web.ApiExceptionHandler} turns them into ProblemDetail responses (D-018).
 *
 * <p>{@code @RestController} = {@code @Controller} + {@code @ResponseBody}: return values are
 * written as JSON instead of being treated as view names.
 */
@RestController
@RequestMapping("/api/documents")
class DocumentController {

	static final int DEFAULT_LIST_LIMIT = 20;

	private final DocumentService service;

	DocumentController(DocumentService service) {
		this.service = service;
	}

	/** 201 Created with a Location header pointing at the new document. */
	@PostMapping
	ResponseEntity<DocumentResponse> create(@Valid @RequestBody CreateDocumentRequest request,
			UriComponentsBuilder uri) {
		Document doc = service.create(request.title());
		// uri starts as this request's scheme, host and port, so Location is an absolute URL.
		URI location = uri.path("/api/documents/{id}").buildAndExpand(doc.id()).toUri();
		return ResponseEntity.created(location).body(DocumentResponse.from(doc));
	}

	/** A malformed UUID in the path fails conversion before this runs: 400. */
	@GetMapping("/{id}")
	DocumentResponse get(@PathVariable UUID id) {
		return DocumentResponse.from(service.get(id));
	}

	/**
	 * Newest first. {@code @Min}/{@code @Max} on a parameter trigger Spring MVC's built-in method
	 * validation; a violation becomes a 400 before the service's own guard is reached.
	 */
	@GetMapping
	List<DocumentResponse> list(@RequestParam(defaultValue = "" + DEFAULT_LIST_LIMIT)
			@Min(1) @Max(DocumentService.MAX_LIST_LIMIT) int limit) {
		return service.listNewest(limit).stream().map(DocumentResponse::from).toList();
	}

	/** Rename with optimistic locking: 200, or 404 unknown id, or 409 stale version. */
	@PatchMapping("/{id}")
	DocumentResponse rename(@PathVariable UUID id, @Valid @RequestBody RenameDocumentRequest request) {
		return DocumentResponse.from(service.rename(id, request.title(), request.version()));
	}

}
