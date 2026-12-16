package dev.reader;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@Profile("!legacy")
@RequestMapping("/api/notes")
@SecurityRequirement(name = "bearerAuth")
final class NoteEditController {
	private static final String SELECT_NOTE = "SELECT id, content, created_at, updated_at, version FROM notes WHERE owner_user_id = ? AND id = ? AND deleted_at IS NULL";
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final AccountLockBoundary afterLock;
	private final int maxHistory;

	NoteEditController(JdbcTemplate jdbc, TransactionTemplate transactions, AccountLockBoundary afterLock,
			@Value("${reader.notes.versions.max-history:50}") int maxHistory) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.afterLock = afterLock;
		this.maxHistory = NotesController.versionHistoryLimit(maxHistory);
	}

	@Operation(summary = "Editar nota", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
			content = @Content(mediaType = "application/json", schema = @Schema(implementation = NotesController.NoteRequest.class))),
			responses = {@ApiResponse(responseCode = "200", description = "Nota atualizada", content = @Content(mediaType = "application/json", schema = @Schema(implementation = NotesController.NoteResponse.class))),
					@ApiResponse(responseCode = "400", description = "Entrada inválida", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "404", description = "Nota não encontrada", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "415", description = "Mídia não suportada", headers = @Header(name = "Accept"), content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "406", description = "Representação não disponível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))})
	@PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	NotesController.NoteResponse update(@PathVariable String id, @RequestBody JsonNode request, Authentication auth) {
		UUID noteId = parseId(id);
		String content = parseContent(request);
		UUID owner = userId(auth);
		NotesController.NoteResponse updated = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			NotesController.NoteResponse current = find(owner, noteId);
			if (current.content().equals(content)) return current;
			int next = current.version() + 1;
			jdbc.update("INSERT INTO note_versions (note_id, version, content, created_at) VALUES (?, ?, ?, ?)",
					noteId, current.version(), current.content(), Timestamp.from(current.updatedAt()));
			if (jdbc.update("UPDATE notes SET content = ?, updated_at = ?, version = ? WHERE owner_user_id = ? AND id = ? AND deleted_at IS NULL",
					content, Timestamp.from(NotesController.now()), next, owner, noteId) == 0) {
				throw new ResponseStatusException(HttpStatus.NOT_FOUND);
			}
			jdbc.update("DELETE FROM note_versions WHERE note_id = ? AND version <= ?", noteId, next - 1 - maxHistory);
			return find(owner, noteId);
		});
		if (updated == null) throw new IllegalStateException("Note update returned no result");
		return updated;
	}

	private NotesController.NoteResponse find(UUID owner, UUID id) {
		List<NotesController.NoteResponse> rows = jdbc.query(SELECT_NOTE, NotesController::mapNote, owner, id);
		return rows.stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}

	private static UUID userId(Authentication auth) {
		if (auth != null && auth.getPrincipal() instanceof ProductPrincipal principal) return principal.userId();
		throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
	}

	private static UUID parseId(String id) {
		try {
			return NoteRequestValidation.id(id);
		} catch (IllegalArgumentException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
	}

	private static String parseContent(JsonNode request) {
		try {
			return NoteRequestValidation.content(request);
		} catch (IllegalArgumentException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
	}
}
