package dev.reader;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.headers.Header;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@Profile("!legacy")
@RequestMapping("/api/auth")
final class ProductAuthController {
	record LoginRequest(String email, String password) {}
	record RefreshRequest(String refreshToken) {}
	private final ProductSessions sessions;
	private final AuthRateLimiter limiter;

	ProductAuthController(ProductSessions sessions, AuthRateLimiter limiter) {
		this.sessions = sessions;
		this.limiter = limiter;
	}

	@Operation(summary = "Autenticar usuário", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
			content = @Content(mediaType = "application/json", schema = @Schema(implementation = LoginRequest.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Sessão criada", headers = @Header(name = "Cache-Control", description = "no-store"), content = @Content(mediaType = "application/json", schema = @Schema(implementation = ProductSessions.Tokens.class))),
			@ApiResponse(responseCode = "401", description = "Credenciais inválidas", headers = @Header(name = "WWW-Authenticate", description = "Bearer"), content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> login(@RequestBody JsonNode body, HttpServletRequest request) {
		String email = text(body, "email");
		String password = text(body, "password");
		if (email == null || password == null || email.length() > 320 || password.getBytes(StandardCharsets.UTF_8).length > 1024) return problem(HttpStatus.BAD_REQUEST);
		if (!limiter.allow(request.getRemoteAddr(), email.trim().toLowerCase(Locale.ROOT))) return tooMany();
		return tokens(sessions.login(email, password));
	}

	@Operation(summary = "Renovar e rotacionar sessão", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
			content = @Content(mediaType = "application/json", schema = @Schema(implementation = RefreshRequest.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Tokens renovados", headers = @Header(name = "Cache-Control", description = "no-store"), content = @Content(mediaType = "application/json", schema = @Schema(implementation = ProductSessions.Tokens.class))),
			@ApiResponse(responseCode = "401", description = "Refresh inválido ou reutilizado", headers = @Header(name = "WWW-Authenticate", description = "Bearer"), content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/refresh", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> refresh(@RequestBody JsonNode body, HttpServletRequest request) {
		String token = text(body, "refreshToken");
		if (token == null || token.length() > 256) return problem(HttpStatus.BAD_REQUEST);
		if (!limiter.allow(request.getRemoteAddr(), token)) return tooMany();
		return tokens(sessions.refresh(token));
	}

	@SecurityRequirement(name = "bearerAuth")
	@PostMapping("/logout")
	ResponseEntity<Void> logout(Authentication auth) {
		if (!(auth.getPrincipal() instanceof ProductPrincipal principal)) throw new IllegalStateException("Authenticated principal is missing");
		sessions.logout(principal);
		return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
	}

	private ResponseEntity<?> tokens(ProductSessions.Tokens tokens) {
		return tokens == null ? problem(HttpStatus.UNAUTHORIZED) : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tokens);
	}
	private ResponseEntity<?> problem(HttpStatus status) {
		var builder = ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
		if (status == HttpStatus.UNAUTHORIZED) builder.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
		return builder.body(ProblemResponses.body(status));
	}
	private ResponseEntity<?> tooMany() {
		return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, "60").cacheControl(CacheControl.noStore())
				.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(ProblemResponses.body(HttpStatus.TOO_MANY_REQUESTS));
	}
	private String text(JsonNode body, String key) {
		JsonNode node = body.isObject() ? body.get(key) : null;
		return node != null && node.isTextual() ? node.textValue() : null;
	}
}
