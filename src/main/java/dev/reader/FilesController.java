package dev.reader;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/files")
@SecurityRequirement(name = "bearerAuth")
@ApiResponse(responseCode = "401", description = "Bearer ausente ou inválido",
		headers = @io.swagger.v3.oas.annotations.headers.Header(name = "WWW-Authenticate", schema = @Schema(type = "string", example = "Bearer")),
		content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
@ApiResponse(responseCode = "503", description = "Serviço de persistência indisponível",
		content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
@Tag(name = "Arquivos privados", description = "SHA-256 hexadecimal minúsculo. Limites padrão IMAGE 10 MiB/4096 px, PDF 25 MiB, COVER 2 MiB/2048 px, THUMBNAIL 512 KiB/512 px. Cota 512 MiB inclui reservas. noteId opcional vincula o arquivo a uma nota própria sem impedir sobrevivência em exclusão da nota. Erros Problem Details: 400 tamanho/checksum/parâmetro, 401 autenticação, 404 arquivo, origem ou nota ausente/alheia/legada, 409 cota/estado/divergência entre noteId e sourceId, 413 limite, 415 formato/dimensões, 503 armazenamento.")
@Profile("!legacy")
@ConditionalOnProperty(name = "reader.files.enabled", havingValue = "true")
final class FilesController {
	private final FileStorage storage;
	private final FileCatalog files;
	private final JdbcTemplate jdbc;
	FilesController(FileStorage storage, FileCatalog files, JdbcTemplate jdbc) {
		this.storage = storage;
		this.files = files;
		this.jdbc = jdbc;
	}
	private UUID owner(Authentication auth) {
		if (auth != null && auth.getPrincipal() instanceof ProductPrincipal principal) return principal.userId();
		throw FileCatalog.error(HttpStatus.UNAUTHORIZED);
	}
	@ExceptionHandler(FileCatalog.Conflict.class)
	ResponseEntity<ProblemDetail> conflict() {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The file operation conflicts with the upload state or available quota.");
		return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
	}
	@ApiResponse(responseCode = "200", description = "Cota da conta", useReturnTypeSchema = true)
	@GetMapping("/quota")
	FileCatalog.Quota quota(Authentication auth) { return files.quota(owner(auth)); }
	@ApiResponse(responseCode = "400", description = "Parâmetros inválidos", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "404", description = "Nota ausente, alheia ou legada", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "200", description = "Arquivos da conta", useReturnTypeSchema = true)
	@GetMapping
	@Operation(description = "Lista os arquivos da conta ordenados por UUID, opcionalmente filtrados por noteId pertencente ao mesmo dono.",
			parameters = @Parameter(name = "noteId", in = ParameterIn.QUERY, required = false, schema = @Schema(type = "string", format = "uuid")))
	List<FileCatalog.Metadata> list(HttpServletRequest request, Authentication auth) {
		return files.list(owner(auth), listQuery(request.getQueryString()));
	}

	@ApiResponse(responseCode = "400", description = "Parâmetros, tamanho real ou checksum inválidos", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "409", description = "Cota insuficiente ou estado incompatível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "413", description = "Limite de bytes excedido", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "415", description = "Categoria, formato ou dimensões incompatíveis", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "201", description = "Arquivo validado e publicado", useReturnTypeSchema = true)
	@PostMapping(consumes = {"image/png", "image/jpeg", "application/pdf"})
	@ResponseStatus(HttpStatus.CREATED)
	@Operation(description = "Corpo binário com Content-Type e Content-Length exatos. O SHA-256 cobre todo o corpo. sourceId e noteId são opcionais e restritos ao mesmo dono.",
			parameters = {
					@Parameter(name = "category", in = ParameterIn.QUERY, required = true, schema = @Schema(implementation = FileStorage.Category.class)),
					@Parameter(name = "sourceId", in = ParameterIn.QUERY, required = false, schema = @Schema(type = "string", format = "uuid")),
					@Parameter(name = "noteId", in = ParameterIn.QUERY, required = false, schema = @Schema(type = "string", format = "uuid"))
			},
			requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content =
			@io.swagger.v3.oas.annotations.media.Content(schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string", format = "binary"))))
	FileCatalog.Metadata upload(Authentication auth, @RequestHeader("X-Content-SHA256") String sha256,
			@RequestHeader("Content-Length") long size, HttpServletRequest request) throws IOException {
		UploadQuery query = uploadQuery(request.getQueryString());
		return storage.direct(owner(auth), new FileStorage.Upload(query.category(), request.getContentType(), size, sha256, query.sourceId(), query.noteId()), request.getInputStream());
	}
	@ApiResponse(responseCode = "400", description = "Parâmetros, tamanho real ou checksum inválidos", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "409", description = "Cota insuficiente ou estado incompatível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "413", description = "Limite de bytes excedido", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "415", description = "Categoria, formato ou dimensões incompatíveis", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "201", description = "Reserva e assinatura do PUT", useReturnTypeSchema = true)
	@PostMapping("/uploads")
	@ResponseStatus(HttpStatus.CREATED)
	@Operation(description = "Reserva PENDING com sourceId e noteId opcionais do mesmo dono. PUT direto no URL por padrão por 5 minutos. Envie os signedHeaders exatamente, incluindo host, tamanho e tipo.")
	FileStorage.Link initiate(Authentication auth, @RequestBody FileStorage.Upload upload) { return storage.initiate(owner(auth), upload); }

	@ApiResponse(responseCode = "400", description = "Parâmetros, tamanho real ou checksum inválidos", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "409", description = "Cota insuficiente ou estado incompatível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "415", description = "Categoria, formato ou dimensões incompatíveis", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "200", description = "Metadados READY", useReturnTypeSchema = true)
	@PostMapping("/{id}/complete")
	FileCatalog.Metadata complete(Authentication auth, @PathVariable UUID id) throws IOException { return storage.complete(owner(auth), id); }
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "200", description = "Metadados do arquivo", useReturnTypeSchema = true)
	@GetMapping("/{id}")
	FileCatalog.Metadata metadata(Authentication auth, @PathVariable UUID id) { return files.get(owner(auth), id).file(); }
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "412", description = "Confirmação divergente", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "428", description = "Confirmação ausente", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "204", description = "Arquivo removido", content = @Content)
	@DeleteMapping("/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(parameters = @Parameter(name = "X-Confirm-Delete", in = ParameterIn.HEADER, required = false,
			description = "UUID do arquivo. Obrigatório quando noStressMode está ligado.", schema = @Schema(type = "string")))
	void delete(Authentication auth, @PathVariable UUID id, @RequestHeader(value = "X-Confirm-Delete", required = false) String confirmation) {
		UUID owner = owner(auth);
		List<Boolean> modes = jdbc.query("SELECT no_stress_mode FROM reader_users WHERE id=?", (rs, n) -> rs.getBoolean(1), owner);
		if (modes.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		if (confirmation == null) {
			if (Boolean.TRUE.equals(modes.getFirst())) throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED);
		} else if (!id.toString().equalsIgnoreCase(confirmation)) {
			throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED);
		}
		files.remove(owner, id);
	}
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "409", description = "Cota insuficiente ou estado incompatível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@GetMapping("/{id}/content")
	@ApiResponse(responseCode = "200", description = "Conteúdo privado validado, enviado como attachment", content = {
			@Content(mediaType = "image/png", schema = @Schema(type = "string", format = "binary")),
			@Content(mediaType = "image/jpeg", schema = @Schema(type = "string", format = "binary")),
			@Content(mediaType = "application/pdf", schema = @Schema(type = "string", format = "binary"))})
	@Operation(description = "Transmite bytes READY com Content-Disposition attachment, Cache-Control private, no-store e nosniff.")
	void content(Authentication auth, @PathVariable UUID id, HttpServletResponse response) throws IOException { storage.stream(owner(auth), id, response); }
	@ApiResponse(responseCode = "404", description = "Recurso ausente ou de outra conta", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "409", description = "Cota insuficiente ou estado incompatível", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))
	@ApiResponse(responseCode = "200", description = "Assinatura do GET", useReturnTypeSchema = true)
	@PostMapping("/{id}/download-url")
	@Operation(description = "URL GET para bytes READY, por padrão por 2 minutos. Quem possuir o URL pode usá-lo até expirar ou o objeto ser removido.")
	FileStorage.Link download(Authentication auth, @PathVariable UUID id) { return storage.download(owner(auth), id); }

	private record UploadQuery(FileStorage.Category category, UUID sourceId, UUID noteId) {}
	private static UUID listQuery(String raw) {
		UUID noteId = null;
		boolean seen = false;
		if (raw != null && !raw.isEmpty()) {
			for (String pair : raw.split("&", -1)) {
				String[] parts = pair.split("=", -1);
				if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw badRequest();
				String name = decode(parts[0]), value = decode(parts[1]);
				if (!"noteId".equals(name) || seen) throw badRequest();
				seen = true;
				noteId = parseId(value);
			}
		}
		return noteId;
	}
	private static UploadQuery uploadQuery(String raw) {
		FileStorage.Category category = null;
		UUID sourceId = null, noteId = null;
		boolean sourceSeen = false, noteSeen = false;
		if (raw != null && !raw.isEmpty()) {
			for (String pair : raw.split("&", -1)) {
				String[] parts = pair.split("=", -1);
				if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw badRequest();
				String name = decode(parts[0]), value = decode(parts[1]);
				switch (name) {
					case "category" -> { if (category != null) throw badRequest(); category = parseCategory(value); }
					case "sourceId" -> { if (sourceSeen) throw badRequest(); sourceSeen = true; sourceId = parseId(value); }
					case "noteId" -> { if (noteSeen) throw badRequest(); noteSeen = true; noteId = parseId(value); }
					default -> throw badRequest();
				}
			}
		}
		if (category == null) throw badRequest();
		return new UploadQuery(category, sourceId, noteId);
	}
	private static String decode(String value) {
		try { return URLDecoder.decode(value, StandardCharsets.UTF_8); }
		catch (IllegalArgumentException ex) { throw badRequest(); }
	}
	private static FileStorage.Category parseCategory(String value) {
		try { return FileStorage.Category.valueOf(value); }
		catch (IllegalArgumentException ex) { throw badRequest(); }
	}
	private static UUID parseId(String value) {
		try { return NoteRequestValidation.id(value); }
		catch (IllegalArgumentException ex) { throw badRequest(); }
	}
	private static org.springframework.web.server.ResponseStatusException badRequest() {
		return FileCatalog.error(HttpStatus.BAD_REQUEST);
	}
}
