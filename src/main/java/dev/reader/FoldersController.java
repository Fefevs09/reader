package dev.reader;

import java.net.URI;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.JsonNode;

@RestController
@Profile("!legacy")
@RequestMapping("/api/folders")
@SecurityRequirement(name = "bearerAuth")
final class FoldersController {
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final int defaultPageSize;

	FoldersController(JdbcTemplate jdbc, TransactionTemplate transactions,
			@org.springframework.beans.factory.annotation.Value("${reader.folders.default-page-size:30}") int defaultPageSize) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		if (defaultPageSize < 1 || defaultPageSize > 100) throw new IllegalArgumentException("reader.folders.default-page-size must be 1..100");
		this.defaultPageSize = defaultPageSize;
	}

	record Folder(UUID id, String name, UUID parentId, String color, String icon, int position) {}
	record FolderResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, maxLength = 200) String name,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) UUID parentId,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true, pattern = "#[0-9A-F]{6}") String color,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true, pattern = "[a-z][a-z0-9-]{0,31}") String icon,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int position) {}
	record FolderPageResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<FolderResponse> items,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int page,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", maximum = "100") int size,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean hasNext) {}
	@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
	record CreateFolderRequest(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, maxLength = 200) String name,
			@Schema(nullable = true) UUID parentId, @Schema(nullable = true, pattern = "#[0-9A-Fa-f]{6}") String color,
			@Schema(nullable = true, pattern = "[a-z][a-z0-9-]{0,31}") String icon) {}
	@Schema(minProperties = 1, additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
	record UpdateFolderRequest(@Schema(minLength = 1, maxLength = 200) String name,
			@Schema(nullable = true, pattern = "#[0-9A-Fa-f]{6}") String color,
			@Schema(nullable = true, pattern = "[a-z][a-z0-9-]{0,31}") String icon) {}
	@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
	record MoveFolderRequest(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) UUID parentId) {}
	@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
	record ReorderFolderRequest(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int position) {}

	@Operation(summary = "Listar pastas do nível", parameters = {
			@io.swagger.v3.oas.annotations.Parameter(name = "page", description = "Página base zero", schema = @Schema(type = "integer", minimum = "0")),
			@io.swagger.v3.oas.annotations.Parameter(name = "size", description = "Itens por página, de 1 a 100", schema = @Schema(type = "integer", minimum = "1", maximum = "100")),
			@io.swagger.v3.oas.annotations.Parameter(name = "parentId", description = "UUID do pai; ausente lista raízes", schema = @Schema(type = "string", format = "uuid"))},
			responses = {
					@ApiResponse(responseCode = "200", description = "Página de pastas diretas", content = @Content(schema = @Schema(implementation = FolderPageResponse.class))),
					@ApiResponse(responseCode = "400", description = "Parâmetros inválidos", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "404", description = "Pai não encontrado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
	FolderPageResponse list(HttpServletRequest request, Authentication auth) {
		Query query = query(request.getQueryString(), defaultPageSize);
		UUID owner = userId(auth);
		return transactions.execute(status -> {
			long offset = (long) query.page() * query.size();
			List<FolderResponse> rows;
			if (query.parentId() == null) {
				rows = jdbc.query("SELECT id,name,parent_id,color,icon,sort_position FROM folders WHERE owner_user_id=? AND parent_id IS NULL AND deleted_at IS NULL ORDER BY sort_position,id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
					(rs, row) -> response(mapFolder(rs, row)), owner, offset, query.size() + 1);
			} else {
				List<ParentPageRow> result = jdbc.query("SELECT parent.id AS verified_parent_id, child.id AS child_id, child.name AS child_name, child.parent_id AS child_parent_id, child.color AS child_color, child.icon AS child_icon, child.sort_position AS child_position "
						+ "FROM folders parent LEFT JOIN (SELECT id,name,parent_id,color,icon,sort_position FROM folders WHERE owner_user_id=? AND parent_id=? AND deleted_at IS NULL ORDER BY sort_position,id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY) child ON TRUE "
						+ "WHERE parent.owner_user_id=? AND parent.id=? AND parent.deleted_at IS NULL ORDER BY child.sort_position,child.id",
					(rs, row) -> new ParentPageRow(
							rs.getObject("child_id", UUID.class) == null ? null : new Folder(rs.getObject("child_id", UUID.class), rs.getString("child_name"), rs.getObject("child_parent_id", UUID.class), rs.getString("child_color"), rs.getString("child_icon"), rs.getInt("child_position"))),
					owner, query.parentId(), offset, query.size() + 1, owner, query.parentId());
				if (result.isEmpty()) throw notFound();
				rows = result.stream().map(ParentPageRow::folder).filter(java.util.Objects::nonNull).map(FoldersController::response).toList();
			}
			boolean hasNext = rows.size() > query.size();
			return new FolderPageResponse(List.copyOf(rows.subList(0, Math.min(rows.size(), query.size()))), query.page(), query.size(), hasNext);
		});
	}

	private record ParentPageRow(Folder folder) {}

	@Operation(responses = {
			@ApiResponse(responseCode = "200", description = "Pasta encontrada", content = @Content(schema = @Schema(implementation = FolderResponse.class))),
			@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Pasta não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
	FolderResponse get(@PathVariable String id, Authentication auth) {
		UUID owner = userId(auth), folderId = parseId(id);
		List<Folder> rows = jdbc.query("SELECT id,name,parent_id,color,icon,sort_position FROM folders WHERE owner_user_id=? AND id=? AND deleted_at IS NULL", this::mapFolder, owner, folderId);
		return rows.stream().findFirst().map(FoldersController::response).orElseThrow(FoldersController::notFound);
	}

	@PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "application/json", schema = @Schema(implementation = CreateFolderRequest.class))),
			responses = {
					@ApiResponse(responseCode = "201", description = "Pasta criada", content = @Content(mediaType = "application/json", schema = @Schema(implementation = FolderResponse.class))),
					@ApiResponse(responseCode = "400", description = "Corpo inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "404", description = "Pai não encontrado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "415", description = "Tipo de mídia não suportado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
					@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	ResponseEntity<FolderResponse> create(@RequestBody JsonNode body, Authentication auth) {
		if (!validObject(body, Set.of("name", "parentId", "color", "icon"))) throw badRequest();
		String name = name(body, true);
		UUID parent = optionalParent(body, false);
		String color = optionalColor(body, "color"), icon = optionalIcon(body, "icon");
		UUID owner = userId(auth);
		FolderResponse result = transactions.execute(status -> {
			lockOwner(owner);
			if (parent != null) requireFolder(owner, parent);
			int position = count(owner, parent);
			UUID id = UUID.randomUUID();
			jdbc.update("INSERT INTO folders(id,owner_user_id,parent_id,name,color,icon,sort_position) VALUES(?,?,?,?,?,?,?)", id, owner, parent, name, color, icon, position);
			return new FolderResponse(id, name, parent, color, icon, position);
		});
		return ResponseEntity.created(URI.create("/api/folders/" + result.id())).body(result);
	}

	@PatchMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "application/json", schema = @Schema(implementation = UpdateFolderRequest.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Pasta atualizada", content = @Content(schema = @Schema(implementation = FolderResponse.class))),
			@ApiResponse(responseCode = "400", description = "Corpo ou UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Pasta não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "415", description = "Tipo de mídia não suportado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	FolderResponse update(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
		UUID folder = parseId(id), owner = userId(auth);
		Set<String> keys = Set.of("name", "color", "icon");
		if (!validObject(body, keys) || body.size() == 0) throw badRequest();
		String name = body.has("name") ? name(body, true) : null;
		String color = body.has("color") ? optionalColor(body, "color") : null;
		String icon = body.has("icon") ? optionalIcon(body, "icon") : null;
		return transactions.execute(status -> {
			lockOwner(owner);
			Folder current = requireFolder(owner, folder);
			String nextName = name == null ? current.name() : name;
			String nextColor = body.has("color") ? color : current.color();
			String nextIcon = body.has("icon") ? icon : current.icon();
			jdbc.update("UPDATE folders SET name=?,color=?,icon=? WHERE owner_user_id=? AND id=?", nextName, nextColor, nextIcon, owner, folder);
			return new FolderResponse(folder, nextName, current.parentId(), nextColor, nextIcon, current.position());
		});
	}

	@PutMapping(value = "/{id}/parent", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "application/json", schema = @Schema(implementation = MoveFolderRequest.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Pasta movida", content = @Content(schema = @Schema(implementation = FolderResponse.class))),
			@ApiResponse(responseCode = "400", description = "Corpo ou UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Pasta ou pai não encontrado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "409", description = "Movimento criaria ciclo", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "415", description = "Tipo de mídia não suportado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	FolderResponse move(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
		UUID folder = parseId(id), owner = userId(auth);
		if (!validObject(body, Set.of("parentId")) || !body.has("parentId")) throw badRequest();
		UUID destination = optionalParent(body, true);
		return transactions.execute(status -> {
			lockOwner(owner);
			Folder current = requireFolder(owner, folder);
			if (java.util.Objects.equals(current.parentId(), destination)) return response(current);
			if (destination != null) {
				requireFolder(owner, destination);
				if (folder.equals(destination) || isDescendant(owner, folder, destination)) throw conflict();
			}
			jdbc.update("UPDATE folders SET sort_position=sort_position-1 WHERE owner_user_id=? AND deleted_at IS NULL AND " + parentPredicate(current.parentId()) + " AND sort_position>?", argsParent(owner, current.parentId(), current.position()));
			int position = count(owner, destination);
			jdbc.update("UPDATE folders SET parent_id=?,sort_position=? WHERE owner_user_id=? AND id=?", destination, position, owner, folder);
			return new FolderResponse(folder, current.name(), destination, current.color(), current.icon(), position);
		});
	}

	@PutMapping(value = "/{id}/position", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(mediaType = "application/json", schema = @Schema(implementation = ReorderFolderRequest.class))), responses = {
			@ApiResponse(responseCode = "200", description = "Posição atualizada", content = @Content(schema = @Schema(implementation = FolderResponse.class))),
			@ApiResponse(responseCode = "400", description = "Posição, corpo ou UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Pasta não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "415", description = "Tipo de mídia não suportado", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	FolderResponse reorder(@PathVariable String id, @RequestBody JsonNode body, Authentication auth) {
		UUID folder = parseId(id), owner = userId(auth);
		if (!validObject(body, Set.of("position")) || !body.has("position") || !body.get("position").isIntegralNumber() || !body.get("position").canConvertToInt()) throw badRequest();
		int target = body.get("position").intValue();
		return transactions.execute(status -> {
			lockOwner(owner);
			Folder current = requireFolder(owner, folder);
			int count = count(owner, current.parentId());
			if (target < 0 || target >= count) throw badRequest();
			if (target < current.position()) jdbc.update("UPDATE folders SET sort_position=sort_position+1 WHERE owner_user_id=? AND deleted_at IS NULL AND " + parentPredicate(current.parentId()) + " AND sort_position>=? AND sort_position<?", reorderArgs(owner, current.parentId(), target, current.position()));
			else if (target > current.position()) jdbc.update("UPDATE folders SET sort_position=sort_position-1 WHERE owner_user_id=? AND deleted_at IS NULL AND " + parentPredicate(current.parentId()) + " AND sort_position>? AND sort_position<=?", reorderArgs(owner, current.parentId(), current.position(), target));
			jdbc.update("UPDATE folders SET sort_position=? WHERE owner_user_id=? AND id=?", target, owner, folder);
			return new FolderResponse(folder, current.name(), current.parentId(), current.color(), current.icon(), target);
		});
	}

	@Operation(responses = {
			@ApiResponse(responseCode = "204", description = "Pasta e subárvore ativa na lixeira"),
			@ApiResponse(responseCode = "400", description = "UUID inválido", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "401", description = "Autenticação necessária", headers = @Header(name = "WWW-Authenticate"), content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "404", description = "Pasta não encontrada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))),
			@ApiResponse(responseCode = "500", description = "Falha inesperada", content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class)))})
	@DeleteMapping("/{id}")
	ResponseEntity<Void> delete(@PathVariable String id, Authentication auth) {
		UUID folder = parseId(id), owner = userId(auth);
		transactions.executeWithoutResult(status -> {
			lockOwner(owner);
			Folder current = requireFolder(owner, folder);
			if (jdbc.update("UPDATE reader_users SET trash_seq=trash_seq+1 WHERE id=?", owner) != 1) throw notFound();
			Long seq = jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, owner);
			if (seq == null) throw notFound();
			List<UUID> batch = activeSubtree(owner, folder);
			if (batch.isEmpty()) throw notFound();
			Timestamp deletedAt = Timestamp.from(NotesController.now());
			for (UUID member : batch) {
				if (jdbc.update("UPDATE folders SET deleted_at=?,trash_root_id=?,trash_seq=? WHERE owner_user_id=? AND id=? AND deleted_at IS NULL", deletedAt, folder, seq, owner, member) != 1) throw notFound();
			}
			jdbc.update("UPDATE folders SET sort_position=sort_position-1 WHERE owner_user_id=? AND deleted_at IS NULL AND " + parentPredicate(current.parentId()) + " AND sort_position>?", argsParent(owner, current.parentId(), current.position()));
		});
		return ResponseEntity.noContent().build();
	}

	@ExceptionHandler(FolderConflictException.class)
	ResponseEntity<ProblemDetail> folderConflict(FolderConflictException exception) {
		return conflictResponse(exception);
	}

	static ResponseEntity<ProblemDetail> conflictResponse(FolderConflictException exception) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
		problem.setType(URI.create("about:blank"));
		return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
	}

	private Folder mapFolder(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
		return new Folder(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("parent_id", UUID.class), rs.getString("color"), rs.getString("icon"), rs.getInt("sort_position"));
	}
	private Folder requireFolder(UUID owner, UUID id) {
		List<Folder> rows = jdbc.query("SELECT id,name,parent_id,color,icon,sort_position FROM folders WHERE owner_user_id=? AND id=? AND deleted_at IS NULL", this::mapFolder, owner, id);
		return rows.stream().findFirst().orElseThrow(FoldersController::notFound);
	}
	private List<UUID> activeSubtree(UUID owner, UUID root) {
		return jdbc.query("WITH RECURSIVE subtree(id) AS (SELECT id FROM folders WHERE owner_user_id=? AND id=? AND deleted_at IS NULL "
				+ "UNION ALL SELECT child.id FROM folders child INNER JOIN subtree node ON child.parent_id=node.id WHERE child.owner_user_id=? AND child.deleted_at IS NULL) "
				+ "SELECT id FROM subtree", (rs, row) -> rs.getObject(1, UUID.class), owner, root, owner);
	}
	private void lockOwner(UUID owner) {
		if (jdbc.query("SELECT id FROM reader_users WHERE id=? FOR UPDATE", (rs, row) -> rs.getObject(1, UUID.class), owner).isEmpty()) throw notFound();
	}
	private int count(UUID owner, UUID parent) {
		Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id=? AND deleted_at IS NULL AND " + parentPredicate(parent), Integer.class, argsParent(owner, parent));
		if (value == null) throw new IllegalStateException("Folder count query returned no result");
		return value;
	}
	private static Object[] argsParent(UUID owner, UUID parent, Object... tail) {
		Object[] args = new Object[1 + (parent == null ? 0 : 1) + tail.length]; args[0] = owner;
		int i = 1; if (parent != null) args[i++] = parent; for (Object item : tail) args[i++] = item; return args;
	}
	private static Object[] reorderArgs(UUID owner, UUID parent, int first, int second) { return argsParent(owner, parent, first, second); }
	private static String parentPredicate(UUID parent) { return parent == null ? "parent_id IS NULL" : "parent_id=?"; }
	private boolean isDescendant(UUID owner, UUID ancestor, UUID candidate) {
		Set<UUID> visited = new HashSet<>(); UUID cursor = candidate;
		while (cursor != null && visited.add(cursor)) {
			if (cursor.equals(ancestor)) return true;
			List<UUID> parents = jdbc.query("SELECT parent_id FROM folders WHERE owner_user_id=? AND id=? AND deleted_at IS NULL", (rs, row) -> rs.getObject(1, UUID.class), owner, cursor);
			cursor = parents.isEmpty() ? null : parents.getFirst();
		}
		if (cursor != null) throw conflict(); return false;
	}
	private static FolderResponse response(Folder folder) { return new FolderResponse(folder.id(), folder.name(), folder.parentId(), folder.color(), folder.icon(), folder.position()); }
	private static UUID userId(Authentication auth) { if (auth != null && auth.getPrincipal() instanceof ProductPrincipal principal) return principal.userId(); throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
	private static String name(JsonNode body, boolean required) {
		JsonNode value = body.get("name"); if (value == null) { if (required) throw badRequest(); return null; }
		if (!value.isTextual()) throw badRequest(); String text = value.textValue().strip();
		if (text.isEmpty() || text.length() > 200 || invalidUnicode(text)) throw badRequest(); return text;
	}
	private static UUID optionalParent(JsonNode body, boolean required) { JsonNode value = body.get("parentId"); if (value == null) { if (required) throw badRequest(); return null; } if (value.isNull()) return null; if (!value.isTextual()) throw badRequest(); return parseId(value.textValue()); }
	private static String optionalColor(JsonNode body, String key) { JsonNode value = body.get(key); if (value == null || value.isNull()) return null; if (!value.isTextual() || !value.textValue().matches("#[0-9A-Fa-f]{6}")) throw badRequest(); return value.textValue().toUpperCase(java.util.Locale.ROOT); }
	private static String optionalIcon(JsonNode body, String key) { JsonNode value = body.get(key); if (value == null || value.isNull()) return null; if (!value.isTextual() || !value.textValue().matches("[a-z][a-z0-9-]{0,31}")) throw badRequest(); return value.textValue(); }
	private static boolean validObject(JsonNode body, Set<String> allowed) { if (body == null || !body.isObject()) return false; Set<String> actual = new HashSet<>(); body.propertyNames().forEach(actual::add); return allowed.containsAll(actual); }
	private static UUID parseId(String id) { try { return NoteRequestValidation.id(id); } catch (IllegalArgumentException ex) { throw badRequest(); } }
	private static Query query(String raw, int defaultPageSize) {
		Integer page = null, size = null; UUID parent = null; boolean parentSeen = false;
		if (raw != null && !raw.isEmpty()) for (String pair : raw.split("&", -1)) {
			String[] parts = pair.split("=", -1); if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw badRequest();
			switch (parts[0]) {
				case "page" -> { if (page != null || !parts[1].matches("0|[1-9][0-9]*")) throw badRequest(); try { page = Integer.valueOf(parts[1]); } catch (NumberFormatException ex) { throw badRequest(); } }
				case "size" -> { if (size != null || !parts[1].matches("[1-9][0-9]*")) throw badRequest(); try { size = Integer.valueOf(parts[1]); } catch (NumberFormatException ex) { throw badRequest(); } }
				case "parentId" -> { if (parentSeen) throw badRequest(); parentSeen = true; parent = parseId(parts[1]); }
				default -> throw badRequest();
			}
		}
		if (page != null && page < 0 || size != null && size > 100) throw badRequest(); return new Query(page == null ? 0 : page, size == null ? defaultPageSize : size, parent);
	}
	private record Query(int page, int size, UUID parentId) {}
	private static boolean invalidUnicode(String text) { if (text.indexOf('\0') >= 0) return true; for (int i=0;i<text.length();i++) { char c=text.charAt(i); if (Character.isHighSurrogate(c)) { if (++i>=text.length()||!Character.isLowSurrogate(text.charAt(i))) return true; } else if (Character.isLowSurrogate(c)) return true; } return false; }
	private static ResponseStatusException badRequest() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
	private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
	private static FolderConflictException conflict() { return new FolderConflictException("The folder operation conflicts with the current folder structure."); }
}

final class FolderConflictException extends RuntimeException {
	private static final long serialVersionUID = 1L;
	FolderConflictException(String detail) { super(detail); }
}
