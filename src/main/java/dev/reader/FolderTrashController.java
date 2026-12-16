package dev.reader;

import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("!legacy")
@SecurityRequirement(name = "bearerAuth")
final class FolderTrashController {
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final AccountLockBoundary afterLock;

	FolderTrashController(JdbcTemplate jdbc, TransactionTemplate transactions, AccountLockBoundary afterLock) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.afterLock = afterLock;
	}

	@Operation(summary = "Restaurar pasta", responses = {
			@ApiResponse(responseCode = "200", description = "Subárvore restaurada", content = @Content(schema = @Schema(implementation = FoldersController.FolderResponse.class))),
			@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Pasta ausente ou fora da lixeira", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "409", description = "Pasta dentro de outra pasta na lixeira", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@PostMapping(value = "/api/trash/folders/{id}/restore", produces = MediaType.APPLICATION_JSON_VALUE)
	FoldersController.FolderResponse restore(@PathVariable String id, Authentication auth) {
		UUID folder = parseId(id);
		UUID owner = userId(auth);
		FoldersController.FolderResponse restored = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			List<Trashed> rows = jdbc.query("SELECT id,name,parent_id,color,icon,trash_root_id FROM folders WHERE owner_user_id=? AND id=? AND deleted_at IS NOT NULL",
					(rs, row) -> new Trashed(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("parent_id", UUID.class), rs.getString("color"), rs.getString("icon"), rs.getObject("trash_root_id", UUID.class)),
					owner, folder);
			if (rows.isEmpty()) throw notFound();
			Trashed current = rows.getFirst();
			if (!folder.equals(current.trashRoot())) throw new FolderConflictException("The folder is inside another folder in the trash.");
			UUID destination = current.parentId();
			if (destination != null && live(owner, destination) == 0) destination = null;
			int position = liveChildren(owner, destination);
			jdbc.update("UPDATE folders SET parent_id=?,sort_position=? WHERE owner_user_id=? AND id=?", destination, position, owner, folder);
			if (jdbc.update("UPDATE folders SET deleted_at=NULL,trash_root_id=NULL,trash_seq=NULL WHERE owner_user_id=? AND trash_root_id=?", owner, folder) == 0) throw notFound();
			return new FoldersController.FolderResponse(folder, current.name(), destination, current.color(), current.icon(), position);
		});
		if (restored == null) throw new IllegalStateException("Folder restore returned no result");
		return restored;
	}

	@Operation(summary = "Excluir pasta em definitivo", parameters = @io.swagger.v3.oas.annotations.Parameter(name = "X-Confirm-Delete", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER, required = false, schema = @Schema(type = "string")),
			responses = {
					@ApiResponse(responseCode = "204", description = "Subárvore excluída"),
					@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "404", description = "Pasta ausente ou fora da lixeira", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "412", description = "Confirmação divergente", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "428", description = "Confirmação ausente", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@DeleteMapping("/api/trash/folders/{id}")
	ResponseEntity<Void> purge(@PathVariable String id, Authentication auth, @RequestHeader(value = "X-Confirm-Delete", required = false) String confirmation) {
		UUID folder = parseId(id);
		UUID owner = userId(auth);
		Boolean removed = transactions.execute(status -> {
			NotesController.lockAccount(jdbc, owner, afterLock);
			DeleteConfirmation.require(jdbc, owner, folder, confirmation);
			return TrashStore.deleteFolder(jdbc, owner, folder);
		});
		if (!Boolean.TRUE.equals(removed)) throw notFound();
		return ResponseEntity.noContent().build();
	}

	@ExceptionHandler(FolderConflictException.class)
	ResponseEntity<ProblemDetail> folderConflict(FolderConflictException exception) {
		return FoldersController.conflictResponse(exception);
	}

	private int live(UUID owner, UUID id) {
		Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id=? AND id=? AND deleted_at IS NULL", Integer.class, owner, id);
		if (value == null) throw new IllegalStateException("Folder count query returned no result");
		return value;
	}

	private int liveChildren(UUID owner, UUID parent) {
		Integer value = parent == null
				? jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id=? AND deleted_at IS NULL AND parent_id IS NULL", Integer.class, owner)
				: jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id=? AND deleted_at IS NULL AND parent_id=?", Integer.class, owner, parent);
		if (value == null) throw new IllegalStateException("Folder count query returned no result");
		return value;
	}

	private record Trashed(UUID id, String name, UUID parentId, String color, String icon, UUID trashRoot) {}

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

	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
}
