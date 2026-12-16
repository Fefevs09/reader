package dev.reader;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("!legacy")
@RequestMapping("/api/notes/{id}/versions")
@SecurityRequirement(name = "bearerAuth")
final class NoteVersionsController {
	private static final int DEFAULT_PAGE_SIZE = 30;
	private static final String SELECT_NOTE = "SELECT id, content, created_at, updated_at, version FROM notes WHERE owner_user_id = ? AND id = ? AND deleted_at IS NULL";
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final AccountLockBoundary afterLock;
	private final int maxHistory;

	NoteVersionsController(JdbcTemplate jdbc, TransactionTemplate transactions, AccountLockBoundary afterLock,
			@Value("${reader.notes.versions.max-history:50}") int maxHistory) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.afterLock = afterLock;
		this.maxHistory = NotesController.versionHistoryLimit(maxHistory);
	}

	record VersionSummary(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") int version,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant createdAt) {}
	record VersionPage(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<VersionSummary> items,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int page,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", maximum = "100") int size,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean hasNext) {}
	record VersionDetail(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID noteId,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") int version,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String content,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant createdAt) {}

	@Operation(summary = "Listar versões anteriores", parameters = {
			@io.swagger.v3.oas.annotations.Parameter(name = "page", description = "Página base zero", schema = @Schema(type = "integer", minimum = "0")),
			@io.swagger.v3.oas.annotations.Parameter(name = "size", description = "Itens por página, de 1 a 100", schema = @Schema(type = "integer", minimum = "1", maximum = "100"))},
			responses = {
					@ApiResponse(responseCode = "200", description = "Versões anteriores, da mais nova para a mais antiga", content = @Content(schema = @Schema(implementation = VersionPage.class))),
					@ApiResponse(responseCode = "400", description = "UUID ou paginação inválidos", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "404", description = "Nota não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
	VersionPage list(@PathVariable String id, HttpServletRequest request, Authentication auth) {
		UUID noteId = parseNoteId(id);
		Query query = query(request.getQueryString());
		UUID owner = userId(auth);
		if (find(owner, noteId) == null) throw notFound();
		long offset = (long) query.page() * query.size();
		List<VersionSummary> rows = jdbc.query("SELECT version, created_at FROM note_versions WHERE note_id = ? ORDER BY version DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
				NoteVersionsController::summary, noteId, offset, query.size() + 1);
		boolean hasNext = rows.size() > query.size();
		return new VersionPage(List.copyOf(rows.subList(0, Math.min(rows.size(), query.size()))), query.page(), query.size(), hasNext);
	}

	@Operation(summary = "Consultar uma versão", responses = {
			@ApiResponse(responseCode = "200", description = "Versão encontrada", content = @Content(schema = @Schema(implementation = VersionDetail.class))),
			@ApiResponse(responseCode = "400", description = "UUID ou número de versão inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Nota ou versão não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@GetMapping(value = "/{version}", produces = MediaType.APPLICATION_JSON_VALUE)
	VersionDetail get(@PathVariable String id, @PathVariable String version, Authentication auth) {
		UUID noteId = parseNoteId(id);
		int number = parseVersion(version);
		NotesController.NoteResponse note = find(userId(auth), noteId);
		if (note == null) throw notFound();
		if (note.version() == number) return new VersionDetail(noteId, number, note.content(), note.updatedAt());
		List<VersionDetail> rows = jdbc.query("SELECT content, created_at FROM note_versions WHERE note_id = ? AND version = ?",
				(rs, row) -> detail(noteId, number, rs), noteId, number);
		return rows.stream().findFirst().orElseThrow(NoteVersionsController::notFound);
	}

	@Operation(summary = "Restaurar uma versão", responses = {
			@ApiResponse(responseCode = "200", description = "Nota com o conteúdo restaurado", content = @Content(schema = @Schema(implementation = NotesController.NoteResponse.class))),
			@ApiResponse(responseCode = "400", description = "UUID ou número de versão inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Nota ou versão não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@PostMapping(value = "/{version}/restore", produces = MediaType.APPLICATION_JSON_VALUE)
	NotesController.NoteResponse restore(@PathVariable String id, @PathVariable String version, Authentication auth) {
		UUID noteId = parseNoteId(id);
		int number = parseVersion(version);
		UUID owner = userId(auth);
		NotesController.NoteResponse restored = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			NotesController.NoteResponse current = find(owner, noteId);
			if (current == null) throw notFound();
			if (current.version() == number) return current;
			List<String> previous = jdbc.query("SELECT content FROM note_versions WHERE note_id = ? AND version = ?",
					(rs, row) -> rs.getString("content"), noteId, number);
			if (previous.isEmpty()) throw notFound();
			String content = previous.getFirst();
			int next = current.version() + 1;
			Instant updatedAt = NotesController.now();
			jdbc.update("INSERT INTO note_versions (note_id, version, content, created_at) VALUES (?, ?, ?, ?)",
					noteId, current.version(), current.content(), Timestamp.from(current.updatedAt()));
			if (jdbc.update("UPDATE notes SET content = ?, updated_at = ?, version = ? WHERE owner_user_id = ? AND id = ? AND deleted_at IS NULL",
					content, Timestamp.from(updatedAt), next, owner, noteId) == 0) {
				throw notFound();
			}
			jdbc.update("DELETE FROM note_versions WHERE note_id = ? AND version <= ?", noteId, next - 1 - maxHistory);
			return new NotesController.NoteResponse(noteId, content, current.createdAt(), updatedAt, next);
		});
		if (restored == null) throw new IllegalStateException("Version restore returned no result");
		return restored;
	}

	private NotesController.NoteResponse find(UUID owner, UUID id) {
		List<NotesController.NoteResponse> rows = jdbc.query(SELECT_NOTE, NotesController::mapNote, owner, id);
		return rows.stream().findFirst().orElse(null);
	}

	private static VersionSummary summary(java.sql.ResultSet rs, int row) throws SQLException {
		Timestamp created = rs.getTimestamp("created_at");
		if (created == null) throw new SQLException("Version timestamp is missing");
		return new VersionSummary(rs.getInt("version"), created.toInstant());
	}

	private static VersionDetail detail(UUID noteId, int version, java.sql.ResultSet rs) throws SQLException {
		Timestamp created = rs.getTimestamp("created_at");
		if (created == null) throw new SQLException("Version timestamp is missing");
		return new VersionDetail(noteId, version, rs.getString("content"), created.toInstant());
	}

	private static UUID userId(Authentication auth) {
		if (auth != null && auth.getPrincipal() instanceof ProductPrincipal principal) return principal.userId();
		throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
	}

	private static UUID parseNoteId(String id) {
		try {
			return NoteRequestValidation.id(id);
		} catch (IllegalArgumentException ex) {
			throw badRequest();
		}
	}

	private static int parseVersion(String version) {
		if (!version.matches("[1-9][0-9]*")) throw badRequest();
		try {
			return Integer.parseInt(version);
		} catch (NumberFormatException ex) {
			throw badRequest();
		}
	}

	private static Query query(String raw) {
		Integer page = null;
		Integer size = null;
		if (raw != null && !raw.isEmpty()) for (String pair : raw.split("&", -1)) {
			String[] parts = pair.split("=", -1);
			if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw badRequest();
			switch (parts[0]) {
				case "page" -> {
					if (page != null || !parts[1].matches("0|[1-9][0-9]*")) throw badRequest();
					try { page = Integer.valueOf(parts[1]); } catch (NumberFormatException ex) { throw badRequest(); }
				}
				case "size" -> {
					if (size != null || !parts[1].matches("[1-9][0-9]*")) throw badRequest();
					try { size = Integer.valueOf(parts[1]); } catch (NumberFormatException ex) { throw badRequest(); }
				}
				default -> throw badRequest();
			}
		}
		if (page != null && page < 0 || size != null && size > 100) throw badRequest();
		return new Query(page == null ? 0 : page, size == null ? DEFAULT_PAGE_SIZE : size);
	}

	private record Query(int page, int size) {}
	private static ResponseStatusException badRequest() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
}
