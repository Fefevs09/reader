package dev.reader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class ApiProblemAdvice extends ResponseEntityExceptionHandler {
	private static final Logger log = LoggerFactory.getLogger(ApiProblemAdvice.class);

	@Override
	protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers,
			HttpStatusCode statusCode, WebRequest request) {
		HttpHeaders responseHeaders = new HttpHeaders();
		responseHeaders.putAll(headers);
		if (statusCode.value() == 401 && responseHeaders.getFirst(HttpHeaders.WWW_AUTHENTICATE) == null) responseHeaders.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
		responseHeaders.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
		return super.createResponseEntity(ProblemResponses.body(statusCode), responseHeaders, statusCode, request);
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<Object> handleUnexpected(Exception exception) {
		log.atError().addKeyValue("event", "request.failure").addKeyValue("status", 500)
				.addKeyValue("exception.class", exception.getClass().getName()).log("Unhandled request failure");
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
		return new ResponseEntity<>(ProblemResponses.body(HttpStatusCode.valueOf(500)), headers,
				HttpStatusCode.valueOf(500));
	}

	@ExceptionHandler(DataAccessResourceFailureException.class)
	ResponseEntity<Object> handleUnavailable(DataAccessResourceFailureException exception) {
		log.atError().addKeyValue("event", "database.unavailable").addKeyValue("status", 503)
				.addKeyValue("exception.class", exception.getClass().getName()).log("Database unavailable");
		return ResponseEntity.status(503).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(ProblemResponses.body(HttpStatusCode.valueOf(503)));
	}
}
