package dev.reader;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("!legacy")
@SecurityRequirement(name = "bearerAuth")
final class NoteTrashController {
	private static final int DEFAULT_PAGE_SIZE = 30;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final AccountLockBoundary afterLock;
	private final int retentionDays;
	private final int emptyTokenSeconds;

	NoteTrashController(JdbcTemplate jdbc, TransactionTemplate transactions, AccountLockBoundary afterLock,
			@Value("${reader.trash.retention-days:30}") int retentionDays,
			@Value("${reader.trash.empty-token-seconds:300}") int emptyTokenSeconds) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.afterLock = afterLock;
		this.retentionDays = TrashStore.retentionDays(retentionDays);
		this.emptyTokenSeconds = TrashStore.emptyTokenSeconds(emptyTokenSeconds);
	}

	record TrashItem(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String type,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant deletedAt,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant purgeAt,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) String name,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) String content) {}
	record TrashPage(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<TrashItem> items,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int page,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", maximum = "100") int size,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean hasNext) {}
	record EmptyToken(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String token,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expiresIn,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int itemCount) {}

	@Operation(summary = "Mover nota para a lixeira", responses = {
			@ApiResponse(responseCode = "204", description = "Nota na lixeira"),
			@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Nota não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@DeleteMapping("/api/notes/{id}")
	ResponseEntity<Void> trash(@PathVariable String id, Authentication auth) {
		UUID noteId = parseId(id);
		UUID owner = userId(auth);
		transactions.executeWithoutResult(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			if (jdbc.update("UPDATE reader_users SET trash_seq = trash_seq + 1 WHERE id=?", owner) == 0) throw notFound();
			Long seq = jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, owner);
			if (seq == null) throw notFound();
			int updated = jdbc.update("UPDATE notes SET deleted_at=?, trash_seq=? WHERE owner_user_id=? AND id=? AND deleted_at IS NULL",
					Timestamp.from(NotesController.now()), seq, owner, noteId);
			if (updated == 0) throw notFound();
		});
		return ResponseEntity.noContent().build();
	}

	@Operation(summary = "Listar a lixeira", parameters = {
			@io.swagger.v3.oas.annotations.Parameter(name = "page", schema = @Schema(type = "integer", minimum = "0")),
			@io.swagger.v3.oas.annotations.Parameter(name = "size", schema = @Schema(type = "integer", minimum = "1", maximum = "100"))},
			responses = {
					@ApiResponse(responseCode = "200", description = "Notas e pastas na lixeira, mais recentes primeiro", content = @Content(schema = @Schema(implementation = TrashPage.class))),
					@ApiResponse(responseCode = "400", description = "Paginação inválida", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@GetMapping(value = "/api/trash", produces = MediaType.APPLICATION_JSON_VALUE)
	TrashPage list(HttpServletRequest request, Authentication auth) {
		Query query = query(request.getQueryString());
		UUID owner = userId(auth);
		long offset = (long) query.page() * query.size();
		List<TrashItem> rows = jdbc.query("SELECT item_type, id, item_name, item_content, deleted_at FROM ("
				+ "SELECT 'NOTE' AS item_type, id, CAST(NULL AS VARCHAR(200)) AS item_name, content AS item_content, deleted_at FROM notes WHERE owner_user_id=? AND deleted_at IS NOT NULL "
				+ "UNION ALL SELECT 'FOLDER', id, name, CAST(NULL AS VARCHAR(10000)), deleted_at FROM folders WHERE owner_user_id=? AND trash_root_id=id"
				+ ") items ORDER BY deleted_at DESC, id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
				(rs, row) -> item(rs.getString("item_type"), rs.getObject("id", UUID.class), rs.getString("item_name"), rs.getString("item_content"), rs.getTimestamp("deleted_at").toInstant()),
				owner, owner, offset, query.size() + 1);
		boolean hasNext = rows.size() > query.size();
		return new TrashPage(List.copyOf(rows.subList(0, Math.min(rows.size(), query.size()))), query.page(), query.size(), hasNext);
	}

	@Operation(summary = "Restaurar nota", responses = {
			@ApiResponse(responseCode = "200", description = "Nota restaurada", content = @Content(schema = @Schema(implementation = NotesController.NoteResponse.class))),
			@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Nota ausente ou fora da lixeira", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@PostMapping(value = "/api/trash/notes/{id}/restore", produces = MediaType.APPLICATION_JSON_VALUE)
	NotesController.NoteResponse restore(@PathVariable String id, Authentication auth) {
		UUID noteId = parseId(id);
		UUID owner = userId(auth);
		NotesController.NoteResponse restored = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			int updated = jdbc.update("UPDATE notes SET deleted_at=NULL, trash_seq=NULL WHERE owner_user_id=? AND id=? AND deleted_at IS NOT NULL", owner, noteId);
			if (updated == 0) throw notFound();
			List<NotesController.NoteResponse> rows = jdbc.query("SELECT id, content, created_at, updated_at, version FROM notes WHERE owner_user_id=? AND id=?",
					NotesController::mapNote, owner, noteId);
			return rows.stream().findFirst().orElseThrow(NoteTrashController::notFound);
		});
		if (restored == null) throw new IllegalStateException("Note restore returned no result");
		return restored;
	}

	@Operation(summary = "Excluir nota em definitivo", parameters = @io.swagger.v3.oas.annotations.Parameter(name = "X-Confirm-Delete", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER, required = false, schema = @Schema(type = "string")),
			responses = {
					@ApiResponse(responseCode = "204", description = "Nota e arquivos vinculados excluídos"),
					@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "404", description = "Nota ausente ou fora da lixeira", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "412", description = "Confirmação divergente", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "428", description = "Confirmação ausente", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@DeleteMapping("/api/trash/notes/{id}")
	ResponseEntity<Void> purge(@PathVariable String id, Authentication auth, @RequestHeader(value = "X-Confirm-Delete", required = false) String confirmation) {
		UUID noteId = parseId(id);
		UUID owner = userId(auth);
		Boolean removed = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			DeleteConfirmation.require(jdbc, owner, noteId, confirmation);
			return TrashStore.deleteNote(jdbc, owner, noteId);
		});
		if (!Boolean.TRUE.equals(removed)) throw notFound();
		return ResponseEntity.noContent().build();
	}

	@Operation(summary = "Emitir token para esvaziar a lixeira", responses = {
			@ApiResponse(responseCode = "200", description = "Token de uso repetível até expirar", headers = @Header(name = "Cache-Control", description = "no-store"), content = @Content(schema = @Schema(implementation = EmptyToken.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@PostMapping(value = "/api/trash/empty-token", produces = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<EmptyToken> issue(Authentication auth) {
		UUID owner = userId(auth);
		EmptyToken issued = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			TrashStore.Issued token = TrashStore.issue(jdbc, owner, emptyTokenSeconds);
			return new EmptyToken(token.token(), emptyTokenSeconds, token.count());
		});
		if (issued == null) throw new IllegalStateException("Empty-token issue returned no result");
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(issued);
	}

	@Operation(summary = "Esvaziar a lixeira", parameters = @io.swagger.v3.oas.annotations.Parameter(name = "X-Confirm-Delete", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER, required = false, schema = @Schema(type = "string")),
			responses = {
					@ApiResponse(responseCode = "204", description = "Itens cobertos pelo token, ou toda a lixeira sem token e com no-stress desligado"),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "412", description = "Token inválido, vencido ou de outra conta", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "428", description = "Token ausente", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@DeleteMapping("/api/trash")
	ResponseEntity<Void> empty(Authentication auth, @RequestHeader(value = "X-Confirm-Delete", required = false) String confirmation) {
		UUID owner = userId(auth);
		transactions.executeWithoutResult(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			if (confirmation == null) {
				if (noStress(owner)) throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED);
				TrashStore.empty(jdbc, owner, null);
			} else if (!TrashStore.applyToken(jdbc, owner, confirmation, NotesController.now())) {
				throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED);
			}
		});
		return ResponseEntity.noContent().build();
	}

	private boolean noStress(UUID owner) {
		List<Boolean> modes = jdbc.query("SELECT no_stress_mode FROM reader_users WHERE id=?", (rs, row) -> rs.getBoolean(1), owner);
		if (modes.isEmpty()) throw notFound();
		return Boolean.TRUE.equals(modes.getFirst());
	}

	private TrashItem item(String type, UUID id, String name, String content, Instant deletedAt) {
		return new TrashItem(type, id, deletedAt, deletedAt.plus(retentionDays, ChronoUnit.DAYS), name, content);
	}

	private static UUID userId(Authentication auth) {
		if (auth != null && auth.getPrincipal() instanceof ProductPrincipal principal) return principal.userId();
		throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
	}

	private static UUID parseId(String id) {
		try {
			return NoteRequestValidation.id(id);
		} catch (IllegalArgumentException ex) {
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
