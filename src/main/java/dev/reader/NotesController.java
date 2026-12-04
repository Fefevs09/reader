package dev.reader;

import java.net.URI;
import java.security.Principal;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.headers.Header;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/notes")
@SecurityRequirement(name = "bearerAuth")
class NotesController {
	private final JdbcTemplate jdbc;

	NotesController(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	record NoteResponse(UUID id, String content) {}
	record NoteRequest(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 10000, description = "String não vazia; sem U+0000 ou substitutos UTF-16 isolados") String content) {}

	@Operation(summary = "Criar nota", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
			content = @Content(mediaType = "application/json", schema = @Schema(implementation = NoteRequest.class))),
			responses = {@ApiResponse(responseCode = "201", description = "Nota criada", headers = @Header(name = "Location", description = "Caminho relativo da nota"), content = @Content(mediaType = "application/json", schema = @Schema(implementation = NoteResponse.class))),
					@ApiResponse(responseCode = "400", description = "Entrada inválida", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "415", description = "Mídia não suportada", headers = @Header(name = "Accept"), content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "406", description = "Representação não disponível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))})
	@PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<NoteResponse> create(@RequestBody JsonNode request, Principal principal) {
		String content;
		try {
			content = NoteRequestValidation.content(request);
		} catch (IllegalArgumentException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
		UUID id = UUID.randomUUID();
		if (principal instanceof Authentication auth && auth.getPrincipal() instanceof ProductPrincipal user) {
			jdbc.update("INSERT INTO notes (id, owner_user_id, content) VALUES (?, ?, ?)", id, user.userId(), content);
		} else {
			jdbc.update("INSERT INTO notes (id, owner, content) VALUES (?, ?, ?)", id, principal.getName(), content);
		}
		return ResponseEntity.created(URI.create("/api/notes/" + id)).body(new NoteResponse(id, content));
	}

	@Operation(summary = "Consultar nota", responses = {
			@ApiResponse(responseCode = "200", description = "Nota encontrada", content = @Content(mediaType = "application/json", schema = @Schema(implementation = NoteResponse.class))),
			@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Nota não encontrada", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "406", description = "Representação não disponível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))})
	@GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
	NoteResponse get(@PathVariable String id, Principal principal) {
		UUID uuid;
		try {
			uuid = NoteRequestValidation.id(id);
		} catch (IllegalArgumentException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
		Object owner = principal.getName();
		String query = "SELECT id, content FROM notes WHERE owner = ? AND id = ?";
		if (principal instanceof Authentication auth && auth.getPrincipal() instanceof ProductPrincipal user) {
			owner = user.userId();
			query = "SELECT id, content FROM notes WHERE owner_user_id = ? AND id = ?";
		}
		List<NoteResponse> results = jdbc.query(query,
				(rs, row) -> new NoteResponse(rs.getObject("id", UUID.class), rs.getString("content")), owner, uuid);
		return results.stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}
}
