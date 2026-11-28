package io.github.impranav14.collab.web;

import java.net.URI;
import java.util.Comparator;
import java.util.List;

import io.github.impranav14.collab.document.DocumentNotFoundException;
import io.github.impranav14.collab.document.StaleDocumentVersionException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns every exception that escapes a controller into an RFC 9457 ProblemDetail response
 * (D-018), content type {@code application/problem+json}.
 *
 * <p>Extending {@link ResponseEntityExceptionHandler} gives correct status codes for Spring MVC's
 * own exceptions (malformed JSON, bad UUID in the path, unknown URL, wrong HTTP method...). Two of
 * them are overridden to list which fields failed. The handlers below add our domain exceptions,
 * plus a last-resort 500. When several handlers match, Spring picks the most specific exception
 * type, so the {@code Exception} handler only sees what nothing else handles.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

	/** One entry of the "errors" property on a 400: which input failed, and why. */
	record InvalidField(String field, String message) {
	}

	@ExceptionHandler(DocumentNotFoundException.class)
	ProblemDetail documentNotFound(DocumentNotFoundException e, HttpServletRequest request) {
		return problem(HttpStatus.NOT_FOUND, "Document not found", e.getMessage(), request);
	}

	/** 409 with both versions, so the client knows what to re-read and retry with (D-017). */
	@ExceptionHandler(StaleDocumentVersionException.class)
	ProblemDetail staleVersion(StaleDocumentVersionException e, HttpServletRequest request) {
		ProblemDetail problem = problem(HttpStatus.CONFLICT, "Stale document version", e.getMessage(), request);
		problem.setProperty("expectedVersion", e.expectedVersion());
		problem.setProperty("currentVersion", e.currentVersion());
		return problem;
	}

	/**
	 * Anything unexpected: a bug, the database down, a CHECK constraint our validation should
	 * have prevented. The client gets a generic message; the details and stack trace go only to
	 * the server log, because they can reveal SQL, table names or configuration.
	 */
	@ExceptionHandler(Exception.class)
	ProblemDetail unexpected(Exception e, HttpServletRequest request) {
		log.error("Unhandled exception while serving {} {}", request.getMethod(), request.getRequestURI(), e);
		return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error",
			"An unexpected error occurred.", request);
	}

	/**
	 * Every Spring MVC exception's response passes through here. Spring Framework 7.1 does not
	 * fill in {@code instance} (checked in Entry 023), so set it to the request path, matching
	 * what {@link #problem} does for our own handlers.
	 */
	@Override
	protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
			HttpStatusCode statusCode, WebRequest request) {
		if (body instanceof ProblemDetail problem && problem.getInstance() == null
				&& request instanceof ServletWebRequest servletRequest) {
			problem.setInstance(URI.create(servletRequest.getRequest().getRequestURI()));
		}
		return super.handleExceptionInternal(ex, body, headers, statusCode, request);
	}

	private static ProblemDetail problem(HttpStatus status, String title, String detail, HttpServletRequest request) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
		problem.setTitle(title);
		problem.setInstance(URI.create(request.getRequestURI()));
		return problem;
	}

	/** A {@code @Valid @RequestBody} failed: list each failing field. */
	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<InvalidField> errors = ex.getBindingResult().getFieldErrors().stream()
			.map(error -> new InvalidField(error.getField(), error.getDefaultMessage()))
			.sorted(BY_FIELD_THEN_MESSAGE)
			.toList();
		return withErrors(ex, ex.getBody(), errors, headers, status, request);
	}

	/** A constrained method parameter, such as {@code @Max(100) int limit}, failed. */
	@Override
	protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<InvalidField> errors = ex.getParameterValidationResults().stream()
			.flatMap(result -> result.getResolvableErrors().stream()
				.map(error -> new InvalidField(result.getMethodParameter().getParameterName(),
					error.getDefaultMessage())))
			.sorted(BY_FIELD_THEN_MESSAGE)
			.toList();
		return withErrors(ex, ex.getBody(), errors, headers, status, request);
	}

	// Validation errors arrive in no defined order; sorting keeps responses (and tests) stable.
	private static final Comparator<InvalidField> BY_FIELD_THEN_MESSAGE =
		Comparator.comparing(InvalidField::field).thenComparing(InvalidField::message);

	private ResponseEntity<Object> withErrors(Exception ex, ProblemDetail body, List<InvalidField> errors,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		body.setDetail("The request has invalid fields.");
		body.setProperty("errors", errors);
		return handleExceptionInternal(ex, body, headers, status, request);
	}

}
