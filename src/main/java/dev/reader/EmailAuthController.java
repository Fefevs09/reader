package dev.reader;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.headers.Header;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@Profile("!legacy")
@RequestMapping("/api/auth")
final class EmailAuthController {
	record EmailRequest(String email) {}
	record VerifyRequest(String token, String password) {}
	record ResetRequest(String token, String newPassword) {}
	private final EmailChallenges challenges;
	private final AuthRateLimiter limiter;
	EmailAuthController(EmailChallenges challenges, AuthRateLimiter limiter) { this.challenges = challenges; this.limiter = limiter; }

	@Operation(summary = "Solicitar cadastro", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = EmailRequest.class))), responses = {
			@ApiResponse(responseCode = "202", description = "Solicitação aceita", content = @Content),
			@ApiResponse(responseCode = "400", description = "Entrada inválida", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/register", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> register(@RequestBody JsonNode body, HttpServletRequest request) { return requestEmail(body, request, "EMAIL_VERIFICATION", true); }

	@Operation(summary = "Reenviar confirmação", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = EmailRequest.class))), responses = {
			@ApiResponse(responseCode = "202", description = "Solicitação aceita", content = @Content),
			@ApiResponse(responseCode = "400", description = "Entrada inválida", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/email-verification/resend", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> resend(@RequestBody JsonNode body, HttpServletRequest request) { return requestEmail(body, request, "EMAIL_VERIFICATION", false); }

	@Operation(summary = "Confirmar email e definir senha", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = VerifyRequest.class))), responses = {
			@ApiResponse(responseCode = "204", description = "Email confirmado", content = @Content),
			@ApiResponse(responseCode = "400", description = "Desafio ou senha inválida", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/email-verification/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> verify(@RequestBody JsonNode body, HttpServletRequest request) { return confirm(body, request, "EMAIL_VERIFICATION", "password"); }

	@Operation(summary = "Solicitar recuperação de senha", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = EmailRequest.class))), responses = {
			@ApiResponse(responseCode = "202", description = "Solicitação aceita", content = @Content),
			@ApiResponse(responseCode = "400", description = "Entrada inválida", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/password-reset/request", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> resetRequest(@RequestBody JsonNode body, HttpServletRequest request) { return requestEmail(body, request, "PASSWORD_RESET", false); }

	@Operation(summary = "Confirmar recuperação de senha", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = ResetRequest.class))), responses = {
			@ApiResponse(responseCode = "204", description = "Senha redefinida", content = @Content),
			@ApiResponse(responseCode = "400", description = "Desafio ou senha inválida", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/password-reset/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> resetConfirm(@RequestBody JsonNode body, HttpServletRequest request) { return confirm(body, request, "PASSWORD_RESET", "newPassword"); }

	private ResponseEntity<?> requestEmail(JsonNode body, HttpServletRequest request, String purpose, boolean create) {
		String email = EmailChallenges.normalizeEmail(text(body, "email"));
		if (email == null) return problem(HttpStatus.BAD_REQUEST);
		if (!limiter.allow(request.getRemoteAddr(), email)) return tooMany();
		challenges.request(email, purpose, create);
		return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).build();
	}
	private ResponseEntity<?> confirm(JsonNode body, HttpServletRequest request, String purpose, String field) {
		String token = text(body, "token");
		String password = text(body, field);
		if (token == null || token.length() > 256 || password == null || password.length() > 1024) return problem(HttpStatus.BAD_REQUEST);
		if (!limiter.allow(request.getRemoteAddr(), token)) return tooMany();
		if (!challenges.confirm(token, password, purpose)) return problem(HttpStatus.BAD_REQUEST);
		return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
	}
	private String text(JsonNode body, String name) { JsonNode node = body.isObject() ? body.get(name) : null; return node != null && node.isTextual() ? node.textValue() : null; }
	private ResponseEntity<?> problem(HttpStatus status) {
		return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(ProblemResponses.body(status));
	}
	private ResponseEntity<?> tooMany() {
		return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, "60").cacheControl(CacheControl.noStore())
				.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(ProblemResponses.body(HttpStatus.TOO_MANY_REQUESTS));
	}
}
