package dev.reader;

import java.net.URI;
import java.security.Principal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.headers.Header;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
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
final class NotesController {
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;

	NotesController(JdbcTemplate jdbc, TransactionTemplate transactions,
			@Value("${reader.notes.versions.max-history:50}") int maxHistory) {
		versionHistoryLimit(maxHistory);
		this.jdbc = jdbc;
		this.transactions = transactions;
	}

	record NoteResponse(UUID id, String content, Instant createdAt, Instant updatedAt, int version) {}
	record NoteRequest(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, maxLength = 10000, description = "String não vazia; sem U+0000 ou substitutos UTF-16 isolados") String content) {}

	static int versionHistoryLimit(int maxHistory) {
		if (maxHistory < 1 || maxHistory > 1000) {
			throw new IllegalArgumentException("reader.notes.versions.max-history must be 1..1000");
		}
		return maxHistory;
	}

	static NoteResponse mapNote(ResultSet rs, int row) throws SQLException {
		Timestamp created = rs.getTimestamp("created_at");
		Timestamp updated = rs.getTimestamp("updated_at");
		if (created == null || updated == null) throw new SQLException("Note timestamps are missing");
		return new NoteResponse(rs.getObject("id", UUID.class), rs.getString("content"), created.toInstant(), updated.toInstant(), rs.getInt("version"));
	}

	static void lockAccount(JdbcTemplate jdbc, UUID owner) {
		if (jdbc.query("SELECT id FROM reader_users WHERE id=? FOR UPDATE", (rs, row) -> rs.getObject(1, UUID.class), owner).isEmpty()) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		}
		afterLock.afterLock(jdbc, owner);
	}

	private static AccountLockBoundary afterLock = (jdbc, owner) -> {};

	static void bindAccountLock(AccountLockBoundary boundary) {
		afterLock = boundary;
	}

	static Instant now() {
		return Instant.now().truncatedTo(ChronoUnit.MICROS);
	}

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
		Instant createdAt = now();
		Timestamp stamp = Timestamp.from(createdAt);
		if (principal instanceof Authentication auth && auth.getPrincipal() instanceof ProductPrincipal user) {
			NoteResponse created = transactions.execute(status -> {
				lockAccount(jdbc, user.userId());
				jdbc.update("INSERT INTO notes (id, owner_user_id, content, created_at, updated_at, version) VALUES (?, ?, ?, ?, ?, 1)",
						id, user.userId(), content, stamp, stamp);
				return new NoteResponse(id, content, createdAt, createdAt, 1);
			});
			if (created == null) throw new IllegalStateException("Note create returned no result");
			return ResponseEntity.created(URI.create("/api/notes/" + id)).body(created);
		}
		jdbc.update("INSERT INTO notes (id, owner, content, created_at, updated_at, version) VALUES (?, ?, ?, ?, ?, 1)",
				id, principal.getName(), content, stamp, stamp);
		return ResponseEntity.created(URI.create("/api/notes/" + id)).body(new NoteResponse(id, content, createdAt, createdAt, 1));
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
		UUID uuid = parseId(id);
		if (principal instanceof Authentication auth && auth.getPrincipal() instanceof ProductPrincipal user) {
			return requireProduct(user.userId(), uuid);
		}
		return requireLegacy(principal.getName(), uuid);
	}

	private NoteResponse requireProduct(UUID owner, UUID id) {
		return require("SELECT id, content, created_at, updated_at, version FROM notes WHERE owner_user_id = ? AND id = ? AND deleted_at IS NULL", owner, id);
	}

	private NoteResponse requireLegacy(String owner, UUID id) {
		return require("SELECT id, content, created_at, updated_at, version FROM notes WHERE owner = ? AND id = ?", owner, id);
	}

	private NoteResponse require(String query, Object owner, UUID id) {
		List<NoteResponse> results = jdbc.query(query, NotesController::mapNote, owner, id);
		return results.stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}

	private static UUID parseId(String id) {
		try {
			return NoteRequestValidation.id(id);
		} catch (IllegalArgumentException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
	}
}
