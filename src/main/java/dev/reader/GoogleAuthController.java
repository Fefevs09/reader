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
@RequestMapping("/api/auth/google")
final class GoogleAuthController {
	record Nonce(String nonce, int expiresIn) {}
	record TokenInput(String idToken) {}
	record ConfirmationInput(String token) {}
	private final GoogleTokenVerifier verifier;
	private final GoogleSignIn signIn;
	private final AuthRateLimiter limiter;
	GoogleAuthController(GoogleTokenVerifier verifier, GoogleSignIn signIn, AuthRateLimiter limiter) {
		this.verifier = verifier; this.signIn = signIn; this.limiter = limiter;
	}
	@Operation(summary = "Gerar nonce Google de uso único", responses = {
			@ApiResponse(responseCode = "200", description = "Nonce válido por 300 segundos", headers = @Header(name = "Cache-Control", description = "no-store"), content = @Content(mediaType = "application/json", schema = @Schema(implementation = Nonce.class))),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "503", description = "Google não configurado", content = @Content(mediaType = "application/problem+json"))})
	@PostMapping("/challenge")
	ResponseEntity<?> challenge(HttpServletRequest request) {
		if (!verifier.configured()) return problem(503);
		if (!limiter.allow(request.getRemoteAddr(), request.getRemoteAddr())) return tooMany();
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Nonce(signIn.nonce(), 300));
	}
	@Operation(summary = "Entrar com Google", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = TokenInput.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Sessão iniciada", headers = @Header(name = "Cache-Control", description = "no-store"), content = @Content(mediaType = "application/json", schema = @Schema(implementation = ProductSessions.Tokens.class))),
			@ApiResponse(responseCode = "202", description = "Confirmação de email externo solicitada", content = @Content),
			@ApiResponse(responseCode = "400", description = "Entrada inválida", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "401", description = "Token ou nonce inválido", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "409", description = "Use o método original da conta", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "503", description = "Verificação indisponível", content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> google(@RequestBody JsonNode body, HttpServletRequest request) {
		String token = text(body, "idToken");
		if (token == null || token.length() > 16384) return problem(400);
		if (!limiter.allow(request.getRemoteAddr(), token)) return tooMany();
		GoogleTokenVerifier.Identity identity;
		try { identity = verifier.verify(token); } catch (GoogleTokenVerifier.Unavailable ex) { return problem(503); }
		if (identity == null) return problem(401);
		return response(signIn.signIn(identity));
	}
	@Operation(summary = "Confirmar email externo do Google", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = ConfirmationInput.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Email confirmado e sessão iniciada", headers = @Header(name = "Cache-Control", description = "no-store"), content = @Content(mediaType = "application/json", schema = @Schema(implementation = ProductSessions.Tokens.class))),
			@ApiResponse(responseCode = "400", description = "Desafio inválido", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "409", description = "Use o método original da conta", content = @Content(mediaType = "application/problem+json")),
			@ApiResponse(responseCode = "429", description = "Limite de tentativas", headers = @Header(name = "Retry-After"), content = @Content(mediaType = "application/problem+json"))})
	@PostMapping(value = "/email-confirmation", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<?> confirm(@RequestBody JsonNode body, HttpServletRequest request) {
		if (!verifier.configured()) return problem(503);
		String token = text(body, "token");
		if (token == null || token.length() > 256) return problem(400);
		if (!limiter.allow(request.getRemoteAddr(), token)) return tooMany();
		return response(signIn.confirm(token));
	}
	private ResponseEntity<?> response(GoogleSignIn.Result result) {
		if (result == null) return problem(503);
		if (result.status() == 200) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result.tokens());
		if (result.status() == 202) return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).build();
		return problem(result.status());
	}
	private ResponseEntity<?> problem(int status) {
		var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
		if (status == 401) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
		return response.body(ProblemResponses.body(HttpStatus.valueOf(status)));
	}
	private ResponseEntity<?> tooMany() {
		return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, "60").cacheControl(CacheControl.noStore())
				.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(ProblemResponses.body(HttpStatus.TOO_MANY_REQUESTS));
	}
	private String text(JsonNode body, String key) { JsonNode node = body.isObject() ? body.get(key) : null; return node != null && node.isTextual() ? node.textValue() : null; }
}
