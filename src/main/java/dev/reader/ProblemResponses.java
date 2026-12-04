package dev.reader;

import java.io.IOException;
import java.net.URI;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

final class ProblemResponses {
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private ProblemResponses() {}

	static ProblemDetail body(HttpStatusCode status) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail(status.value()));
		problem.setType(URI.create("about:blank"));
		problem.setTitle(title(status.value()));
		return problem;
	}

	static void write(HttpServletResponse response, int status) throws IOException {
		response.setStatus(status);
		response.setContentType("application/problem+json");
		JSON.writeValue(response.getOutputStream(), body(HttpStatusCode.valueOf(status)));
	}

	private static String title(int status) {
		return switch (status) {
			case 400 -> "Bad Request";
			case 401 -> "Unauthorized";
			case 403 -> "Forbidden";
			case 404 -> "Not Found";
			case 405 -> "Method Not Allowed";
			case 406 -> "Not Acceptable";
			case 409 -> "Conflict";
			case 415 -> "Unsupported Media Type";
			case 429 -> "Too Many Requests";
			case 503 -> "Service Unavailable";
		default -> status >= 500 ? "Internal Server Error" : "Request Failed";
		};
	}

	private static String detail(int status) {
		return switch (status) {
			case 400 -> "The request is invalid.";
			case 401 -> "Authentication is required.";
			case 403 -> "Access is denied.";
			case 404 -> "The requested resource was not found.";
			case 405 -> "The method is not allowed for this resource.";
			case 406 -> "The requested representation is not available.";
			case 409 -> "Use the original sign-in method for this account.";
			case 415 -> "The request media type is not supported.";
			case 429 -> "Too many requests.";
			case 503 -> "The service is temporarily unavailable.";
		default -> status >= 500 ? "An unexpected error occurred." : "The request could not be completed.";
		};
	}
}
