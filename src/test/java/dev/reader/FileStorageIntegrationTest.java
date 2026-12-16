package dev.reader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import org.springframework.mock.env.MockEnvironment;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class FileStorageIntegrationTest {
	private static final String BUCKET = "reader-integration";
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private final HttpClient http = HttpClient.newHttpClient();
	private String base;
	private String token;

	@Test
	void h2Storage() throws Exception { verify(Map.of("spring.datasource.url", "jdbc:h2:mem:" + UUID.randomUUID())); }

	void verify(Map<String,Object> database) throws Exception {
		try (var s3 = new GenericContainer<>("bitnamilegacy/minio:2025.7.23").withExposedPorts(9000)
				.withEnv("MINIO_ROOT_USER", "reader-test").withEnv("MINIO_ROOT_PASSWORD", "reader-test-secret")
				.waitingFor(new WaitAllStrategy()
						.withStrategy(Wait.forLogMessage(".*\\*\\* Starting MinIO \\*\\*.*", 1))
						.withStrategy(Wait.forHttp("/minio/health/ready").forPort(9000)))) {
			s3.start();
			try (var proxy = new S3Proxy(s3.getHost(), s3.getMappedPort(9000))) {
				proxy.start();
			var props = new HashMap<>(database);
			props.putAll(Map.of("reader.files.enabled", true, "reader.files.endpoint", proxy.endpoint(),
					"reader.files.access-key", "reader-test", "reader.files.secret-key", "reader-test-secret", "reader.files.bucket", BUCKET,
					"reader.files.quota-bytes", 16384, "reader.files.cleanup-ms", 3600000, "server.port", 0));
			props.put("reader.files.public-endpoint", "http://127.0.0.1:" + s3.getMappedPort(9000));
			props.put("reader.auth.username", "docs-reader");
			props.put("reader.auth.password", "test-docs-password");
			try (var app = new SpringApplicationBuilder(ReaderApplication.class).profiles("docs").initializers(ctx -> {
					ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("storage-it", props));
					AccountLockBoundaryOverride.install(ctx);
				}).run()) {
				var db = app.getBean(JdbcTemplate.class);
				var client = app.getBean(S3Client.class);
				client.createBucket(b -> b.bucket(BUCKET));
				var storage = app.getBean(FileStorage.class);
				var files = app.getBean(FileCatalog.class);
				var sessions = app.getBean(ProductSessions.class);
				base = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort() + "/api/files";
				var docs = HttpRequest.newBuilder(URI.create(base.replace("/api/files", "/v3/api-docs"))).header("Authorization",
						"Basic " + java.util.Base64.getEncoder().encodeToString("docs-reader:test-docs-password".getBytes(StandardCharsets.UTF_8)));
				var apiDoc = json(send(docs.GET()), 200);
				var paths = apiDoc.path("paths");
				assertTrue(paths.has("/api/files/uploads"));
				assertTrue(paths.path("/api/files/{id}/content").path("get").path("responses").path("200").path("content").has("image/png"));
				assertTrue(paths.path("/api/files").path("get").path("parameters").valueStream().anyMatch(p -> "noteId".equals(p.path("name").asText())));
				assertTrue(paths.path("/api/files").path("get").path("responses").has("404"));
				assertTrue(paths.path("/api/files").path("post").path("parameters").valueStream().anyMatch(p -> "noteId".equals(p.path("name").asText())));
				assertTrue(apiDoc.path("components").path("schemas").path("Upload").path("properties").has("noteId"));
				assertTrue(apiDoc.path("components").path("schemas").path("Metadata").path("properties").has("noteId"));
				UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
				for (UUID id : List.of(owner, other)) db.update("INSERT INTO reader_users(id,email) VALUES(?,?)", id, id + "@example.test");
				token = sessions.issue(owner).accessToken();
				String foreign = sessions.issue(other).accessToken();
				byte[] data = sampleImage("png", 2, 2);
				byte[] jpeg = sampleImage("jpeg", 4, 4);
				byte[] thumb = sampleImage("png", 3, 3);
				byte[] pdf = samplePdf();
				String sha = FilePayload.sha256(data);
				String upload = JSON.writeValueAsString(new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, null));
				var reservation = json(post("/uploads", upload), 201);
				assertEquals("127.0.0.1", URI.create(reservation.path("url").asText()).getHost());
				assertTrue(reservation.path("signedHeaders").has("content-length"));
				assertTrue(reservation.path("signedHeaders").has("content-type"));
				assertEquals(403, put(reservation, new byte[data.length - 1]));
				String path = "/" + reservation.path("id").asText();
				UUID id = UUID.fromString(path.substring(1));
				assertEquals(409, send(req(path + "/content", token).GET()).statusCode());
				assertTrue(json(post(path + "/download-url", ""), 409).path("detail").asText().contains("upload state"));
				assertEquals(200, put(reservation, data));
				assertEquals("READY", json(post(path + "/complete", ""), 200).path("state").asText());
				assertFalse(files.unreferenced("reader/files/final/" + id));
				assertFalse(files.unreferenced("reader/files/stage/" + id));
				byte[] corrupt = data.clone();
				corrupt[10] ^= 1;
				assertEquals(200, put(reservation, corrupt));
				storage.clean();
				verifyContentAndSignedGet(path, "image/png", data);
				var unsigned = URI.create(json(post(path + "/download-url", ""), 200).path("url").asText().split("\\?", 2)[0]);
				assertEquals(403, send(HttpRequest.newBuilder(unsigned).GET()).statusCode());

				UUID jpegId = verifyRoundTrip(FileStorage.Category.IMAGE, "image/jpeg", jpeg, null, null, false);
				UUID pngId = verifyRoundTrip(FileStorage.Category.IMAGE, "image/png", data, null, null, true);
				UUID pdfId = verifyRoundTrip(FileStorage.Category.PDF, "application/pdf", pdf, null, null, false);
				UUID thumbId = verifyRoundTrip(FileStorage.Category.THUMBNAIL, "image/png", thumb, id, null, true);
				long activeBytes = (long) data.length + jpeg.length + data.length + pdf.length + thumb.length;
				assertEquals(activeBytes, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
				assertEquals(5, json(send(req("", token).GET()), 200).size());

				verifyAuthorization(path, id, foreign, data, sha, upload);
				writeFailureAndRecovery(proxy, storage, client, db, id, data, jpeg, pdf, activeBytes);
				UUID accountNote = UUID.randomUUID();
				db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", accountNote, owner, "account note");
				UUID accountLinkedId = verifyNoteLinks(owner, other, id, accountNote, files, storage, client, db, data, pdf);
				verifyQueryValidation(id, accountNote, data, sha);
				verifyOpenApiSchemas(apiDoc, id, accountLinkedId, accountNote, data, sha);
				verifyDeleteConfirmation(upload);
				verifyReserveNoteDeleteRace(owner, storage, db, data);

				activeFinalization(owner, files, storage, db, data);
				latePut(owner, files, client, app.getBean(S3Presigner.class), db, data);
				expiredSignature(owner, files, client, app.getBean(S3Presigner.class), data);
				var source = new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, id, null);
				var related = json(post("/uploads", JSON.writeValueAsString(source)), 201);
				var pdfDownload = json(post("/" + pdfId + "/download-url", ""), 200).path("url").asText();
				assertEquals(204, send(deleteFile("/" + related.path("id").asText(), token)).statusCode());
				assertEquals(415, direct(corrupt, FilePayload.sha256(corrupt)));
				assertEquals(400, direct(data, "0".repeat(64)));
				var wrongSize = json(post("/uploads", upload), 201);
				String stage = "reader/files/stage/" + wrongSize.path("id").asText();
				client.putObject(r -> r.bucket(BUCKET).key(stage), software.amazon.awssdk.core.sync.RequestBody.fromBytes(new byte[data.length + 1]));
				assertEquals(400, post("/" + wrongSize.path("id").asText() + "/complete", "").statusCode());
				assertEquals(413, post("/uploads", upload.replace("\"size\":" + data.length, "\"size\":3000000")).statusCode());
				var invalid = json(post("/uploads", upload), 201);
				assertEquals(200, put(invalid, data));
				assertEquals(200, put(invalid, corrupt));
				assertEquals(400, post("/" + invalid.path("id").asText() + "/complete", "").statusCode());

				var quotaBeforeRace = json(send(req("/quota", token).GET()), 200);
				long usedBeforeRace = quotaBeforeRace.path("usedBytes").asLong();
				long raceSize = (quotaBeforeRace.path("limitBytes").asLong() - usedBeforeRace) / 2 + 1;
				var responses = new ArrayList<CompletableFuture<HttpResponse<String>>>();
				for (int i = 0; i < 2; i++) responses.add(http.sendAsync(req("/uploads", token).header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(upload.replace("\"size\":" + data.length, "\"size\":" + raceSize))).build(), HttpResponse.BodyHandlers.ofString()));
				var attempts = responses.stream().map(CompletableFuture::join).toList();
				assertEquals(List.of(201,409), attempts.stream().map(HttpResponse::statusCode).sorted().toList());
				String pending = json(attempts.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow(), 201).path("id").asText();
				db.update("UPDATE reader_files SET lease_until=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1)), UUID.fromString(pending));
				storage.clean();
				assertEquals(404, send(req("/" + pending, token).GET()).statusCode());
				assertEquals(usedBeforeRace, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());

				for (UUID extra : List.of(jpegId, pngId, pdfId, thumbId)) assertEquals(204, send(deleteFile("/" + extra, token)).statusCode());
				storage.clean();
				assertEquals(404, http.send(HttpRequest.newBuilder(URI.create(pdfDownload)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
				assertEquals(204, send(deleteFile(path, token)).statusCode());
				verifyRetentionPurge(app.getBean(TrashPurge.class), owner, storage, client, db, data);
				UUID seamFile = verifyRoundTrip(FileStorage.Category.IMAGE, "image/png", data, null, null, true);
				AccountLockBoundaryOverride.flipOwner.set(owner);
				try {
					var seamDelete = send(HttpRequest.newBuilder(URI.create(base + "/" + seamFile)).header("Authorization", "Bearer " + token).DELETE());
					assertEquals(204, seamDelete.statusCode(), seamDelete.body());
				} finally {
					AccountLockBoundaryOverride.flipOwner.set(null);
				}
				assertEquals(404, send(req("/" + seamFile, token).GET()).statusCode());
				assertEquals(204, send(HttpRequest.newBuilder(URI.create(base.replace("/files", "/me"))).header("Authorization", "Bearer " + token).header("X-Confirm-Delete", owner.toString()).DELETE()).statusCode());
				assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM notes WHERE owner_user_id=?", Integer.class, owner));
				assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM reader_files WHERE owner_id=?", Integer.class, owner));
				assertTrue(db.queryForObject("SELECT COUNT(*) FROM file_deletions", Integer.class) > 0);
				// A worker pointed at an unavailable bucket must retain its durable jobs.
				var unavailable = new FileStorage(client, app.getBean(S3Presigner.class), files,
						new MockEnvironment().withProperty("reader.files.bucket", "missing-test-bucket"));
				assertThrows(S3Exception.class, unavailable::clean);
				assertTrue(files.due().contains("reader/files/final/" + id));
				assertTrue(files.due().contains("reader/files/final/" + accountLinkedId));
				storage.clean();
				assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + id)));
				assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + accountLinkedId)));
				assertEquals(200, put(reservation, data));
				db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP");
				storage.clean();
				assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM file_deletions", Integer.class));
				assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/stage/" + id)));
				}
			}
		}
	}
	private UUID verifyRoundTrip(FileStorage.Category category, String mediaType, byte[] data, UUID sourceId, UUID noteId, boolean directUpload) throws Exception {
		String sha = FilePayload.sha256(data);
		JsonNode metadata;
		if (directUpload) {
			String query = "?category=" + category.name()
					+ (sourceId == null ? "" : "&sourceId=" + sourceId)
					+ (noteId == null ? "" : "&noteId=" + noteId);
			metadata = json(send(req(query, token).header("Content-Type", mediaType).header("X-Content-SHA256", sha)
					.POST(HttpRequest.BodyPublishers.ofByteArray(data))), 201);
		} else {
			var reservation = json(post("/uploads", JSON.writeValueAsString(new FileStorage.Upload(category, mediaType, data.length, sha, sourceId, noteId))), 201);
			assertTrue(reservation.path("signedHeaders").has("content-length"));
			assertTrue(reservation.path("signedHeaders").has("content-type"));
			assertEquals(200, put(reservation, data));
			metadata = json(post("/" + reservation.path("id").asText() + "/complete", ""), 200);
		}
		UUID id = UUID.fromString(metadata.path("id").asText());
		assertEquals(category.name(), metadata.path("category").asText());
		assertEquals(mediaType, metadata.path("mediaType").asText());
		assertEquals(data.length, metadata.path("size").asLong());
		assertEquals(sha, metadata.path("sha256").asText());
		assertEquals("READY", metadata.path("state").asText());
		if (sourceId != null) assertEquals(sourceId.toString(), metadata.path("sourceId").asText());
		if (noteId == null) assertTrue(metadata.path("noteId").isNull());
		else assertEquals(noteId.toString(), metadata.path("noteId").asText());
		var fetched = json(send(req("/" + id, token).GET()), 200);
		assertEquals(metadata, fetched);
		verifyContentAndSignedGet("/" + id, mediaType, data);
		return id;
	}
	private void verifyContentAndSignedGet(String path, String mediaType, byte[] expected) throws Exception {
		var content = http.send(req(path + "/content", token).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, content.statusCode());
		assertArrayEquals(expected, content.body());
		assertEquals(mediaType, content.headers().firstValue("Content-Type").orElseThrow());
		assertEquals("attachment", content.headers().firstValue("Content-Disposition").orElseThrow());
		assertEquals("private, no-store", content.headers().firstValue("Cache-Control").orElseThrow());
		assertEquals("nosniff", content.headers().firstValue("X-Content-Type-Options").orElseThrow());
		var get = json(post(path + "/download-url", ""), 200);
		var signed = http.send(HttpRequest.newBuilder(URI.create(get.path("url").asText())).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, signed.statusCode());
		assertArrayEquals(expected, signed.body());
		assertEquals("attachment", signed.headers().firstValue("Content-Disposition").orElseThrow());
		assertEquals("private, no-store", signed.headers().firstValue("Cache-Control").orElseThrow());
	}
	private void verifyAuthorization(String path, UUID id, String foreign, byte[] data, String sha, String upload) throws Exception {
		for (var unauthenticated : List.of(
				HttpRequest.newBuilder(URI.create(base + "/quota")).GET().build(),
				HttpRequest.newBuilder(URI.create(base)).GET().build(),
				HttpRequest.newBuilder(URI.create(base + "/uploads")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(upload)).build(),
				HttpRequest.newBuilder(URI.create(base + "?category=IMAGE")).header("Content-Type", "image/png").header("X-Content-SHA256", sha).POST(HttpRequest.BodyPublishers.ofByteArray(data)).build(),
				HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
				HttpRequest.newBuilder(URI.create(base + path + "/content")).GET().build(),
				HttpRequest.newBuilder(URI.create(base + path + "/complete")).POST(HttpRequest.BodyPublishers.noBody()).build(),
				HttpRequest.newBuilder(URI.create(base + path + "/download-url")).POST(HttpRequest.BodyPublishers.noBody()).build(),
				HttpRequest.newBuilder(URI.create(base + path)).DELETE().build())) {
			var res = http.send(unauthenticated, HttpResponse.BodyHandlers.discarding());
			assertEquals(401, res.statusCode());
			assertTrue(res.headers().firstValue("WWW-Authenticate").orElse("").startsWith("Bearer"));
		}
		var pendingReservation = json(post("/uploads", upload), 201);
		String pendingPath = "/" + pendingReservation.path("id").asText();
		for (String targetPath : List.of(path, pendingPath)) {
			for (String endpoint : List.of(targetPath, targetPath + "/content")) assertEquals(404, send(req(endpoint, foreign).GET()).statusCode());
			for (String endpoint : List.of(targetPath + "/complete", targetPath + "/download-url")) assertEquals(404, send(req(endpoint, foreign).POST(HttpRequest.BodyPublishers.noBody())).statusCode());
			assertEquals(404, send(deleteFile(targetPath, foreign)).statusCode());
		}
		assertEquals(204, send(deleteFile(pendingPath, token)).statusCode());
		var source = new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, id, null);
		assertEquals(404, send(req("/uploads", foreign).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(source)))).statusCode());
		assertEquals(404, send(req("?category=THUMBNAIL&sourceId=" + id, foreign).header("Content-Type", "image/png").header("X-Content-SHA256", sha)
				.POST(HttpRequest.BodyPublishers.ofByteArray(data))).statusCode());
		assertEquals(0, json(send(req("", foreign).GET()), 200).size());
		assertEquals(0, json(send(req("/quota", foreign).GET()), 200).path("usedBytes").asLong());
	}
	private void writeFailureAndRecovery(S3Proxy proxy, FileStorage storage, S3Client client, JdbcTemplate db,
			UUID activeId, byte[] activeData, byte[] jpeg, byte[] pdf, long activeBytes) throws Exception {
		List<String> existingDeletions = db.queryForList("SELECT object_key FROM file_deletions", String.class);
		int activeCount = json(send(req("", token).GET()), 200).size();

		proxy.failFinalWrite.set(true);
		proxy.writeOrphanOnFail.set(false);
		String failedId;
		try {
			var directFailure = send(req("?category=IMAGE", token).header("Content-Type", "image/jpeg")
					.header("X-Content-SHA256", FilePayload.sha256(jpeg)).POST(HttpRequest.BodyPublishers.ofByteArray(jpeg)));
			assertEquals(503, json(directFailure, 503).path("status").asInt());
			assertEquals(activeBytes, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
			assertEquals(activeCount, json(send(req("", token).GET()), 200).size());

			var pending = json(post("/uploads", JSON.writeValueAsString(new FileStorage.Upload(
					FileStorage.Category.PDF, "application/pdf", pdf.length, FilePayload.sha256(pdf), null, null))), 201);
			failedId = pending.path("id").asText();
			assertEquals(activeBytes + pdf.length, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
			assertEquals(200, put(pending, pdf));
			proxy.writeOrphanOnFail.set(true);
			var completeFailure = post("/" + failedId + "/complete", "");
			assertEquals(503, json(completeFailure, 503).path("status").asInt());
			assertEquals(activeBytes, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
			assertEquals(404, send(req("/" + failedId, token).GET()).statusCode());
			assertEquals(pdf.length, client.headObject(r -> r.bucket(BUCKET).key("reader/files/stage/" + failedId)).contentLength());
			assertEquals(pdf.length, client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + failedId)).contentLength());
			assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key IN (?,?)",
					Integer.class, "reader/files/stage/" + failedId, "reader/files/final/" + failedId));
		} finally {
			proxy.failFinalWrite.set(false);
			proxy.writeOrphanOnFail.set(false);
		}
		var failedKeys = db.queryForList("SELECT object_key FROM file_deletions", String.class).stream()
				.filter(key -> !existingDeletions.contains(key)).toList();
		assertEquals(3, failedKeys.size());
		verifyContentAndSignedGet("/" + activeId, "image/png", activeData);
		storage.clean();
		storage.sweep(Instant.now().plusSeconds(10));
		for (String key : failedKeys) {
			assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, key));
		}
		assertEquals(pdf.length, client.headObject(r -> r.bucket(BUCKET).key("reader/files/stage/" + failedId)).contentLength());
		assertEquals(pdf.length, client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + failedId)).contentLength());
		assertEquals(activeData.length, client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + activeId)).contentLength());

		for (String key : failedKeys) db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP WHERE object_key=?", key);
		storage.clean();
		storage.sweep(Instant.now().plusSeconds(10));
		for (String key : failedKeys) {
			assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, key));
			assertEquals(404, assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key(key))).statusCode());
		}
		assertEquals(activeBytes, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		verifyContentAndSignedGet("/" + activeId, "image/png", activeData);

		UUID recoveredId = verifyRoundTrip(FileStorage.Category.PDF, "application/pdf", pdf, null, null, false);
		assertEquals(activeBytes + pdf.length, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		assertEquals(204, send(deleteFile("/" + recoveredId, token)).statusCode());
		storage.clean();
		assertEquals(activeBytes, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
	}
	private UUID verifyNoteLinks(UUID owner, UUID other, UUID unlinkedId, UUID accountNote, FileCatalog files,
			FileStorage storage, S3Client client, JdbcTemplate db, byte[] data, byte[] pdf) throws Exception {
		UUID noteA = UUID.randomUUID(), noteB = UUID.randomUUID(), emptyNote = UUID.randomUUID();
		UUID foreignNote = UUID.randomUUID(), legacyNote = UUID.randomUUID(), missingNote = UUID.randomUUID();
		db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", noteA, owner, "note A");
		db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", noteB, owner, "note B");
		db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", emptyNote, owner, "empty");
		db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", foreignNote, other, "foreign");
		db.update("INSERT INTO notes(id, owner, content) VALUES (?, ?, ?)", legacyNote, "legacy-user", "legacy");

		String sha = FilePayload.sha256(data);
		UUID noteADirect = verifyRoundTrip(FileStorage.Category.IMAGE, "image/png", data, null, noteA, true);
		UUID noteAUpload = verifyRoundTrip(FileStorage.Category.PDF, "application/pdf", pdf, null, noteA, false);
		UUID noteBFile = verifyRoundTrip(FileStorage.Category.COVER, "image/png", data, null, noteB, false);
		UUID accountLinked = verifyRoundTrip(FileStorage.Category.IMAGE, "image/png", data, null, accountNote, true);

		var expectedNoteA = List.of(noteADirect.toString(), noteAUpload.toString()).stream().sorted().toList();
		var filteredA = json(send(req("?noteId=" + noteA, token).GET()), 200);
		assertEquals(expectedNoteA, filteredA.valueStream().map(n -> n.path("id").asText()).toList());
		assertTrue(filteredA.valueStream().allMatch(n -> noteA.toString().equals(n.path("noteId").asText())));
		var filteredB = json(send(req("?noteId=" + noteB, token).GET()), 200);
		assertEquals(List.of(noteBFile.toString()), filteredB.valueStream().map(n -> n.path("id").asText()).toList());
		assertEquals(0, json(send(req("?noteId=" + emptyNote, token).GET()), 200).size());
		assertEquals(400, send(req("?noteId=not-a-uuid", token).GET()).statusCode());
		assertTrue(json(send(req("", token).GET()), 200).size() >= 9);

		JsonNode expectedList404 = json(send(req("?noteId=" + missingNote, token).GET()), 404);
		JsonNode expectedDirect404 = json(send(req("?category=IMAGE&noteId=" + missingNote, token)
				.header("Content-Type", "image/png").header("X-Content-SHA256", sha)
				.POST(HttpRequest.BodyPublishers.ofByteArray(data))), 404);
		JsonNode expectedUpload404 = json(post("/uploads", JSON.writeValueAsString(
				new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, missingNote))), 404);
		for (UUID inaccessible : List.of(foreignNote, missingNote, legacyNote)) {
			assertEquals(expectedList404, json(send(req("?noteId=" + inaccessible, token).GET()), 404));
			assertEquals(expectedDirect404, json(send(req("?category=IMAGE&noteId=" + inaccessible, token)
					.header("Content-Type", "image/png").header("X-Content-SHA256", sha)
					.POST(HttpRequest.BodyPublishers.ofByteArray(data))), 404));
			assertEquals(expectedUpload404, json(post("/uploads", JSON.writeValueAsString(
					new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, inaccessible))), 404));
		}

		// Conflict 409 when sourceId is linked to noteA and noteId explicitly diverges to noteB.
		assertEquals(409, post("/uploads", JSON.writeValueAsString(
				new FileStorage.Upload(FileStorage.Category.THUMBNAIL, "image/png", data.length, sha, noteADirect, noteB))).statusCode());
		assertEquals(409, send(req("?category=THUMBNAIL&sourceId=" + noteADirect + "&noteId=" + noteB, token)
				.header("Content-Type", "image/png").header("X-Content-SHA256", sha)
				.POST(HttpRequest.BodyPublishers.ofByteArray(data))).statusCode());
		// Ownership of noteId is still checked before sourceId divergence (404).
		assertEquals(404, post("/uploads", JSON.writeValueAsString(
				new FileStorage.Upload(FileStorage.Category.THUMBNAIL, "image/png", data.length, sha, noteADirect, foreignNote))).statusCode());
		// Matching noteId, omitted noteId, and unlinked sourceId remain valid.
		UUID sameNoteChild = verifyRoundTrip(FileStorage.Category.THUMBNAIL, "image/png", data, noteADirect, noteA, true);
		UUID omittedNoteChild = verifyRoundTrip(FileStorage.Category.THUMBNAIL, "image/png", data, noteADirect, null, true);
		UUID fromUnlinkedSource = verifyRoundTrip(FileStorage.Category.THUMBNAIL, "image/png", data, unlinkedId, noteA, true);

		long quotaBeforeTrash = json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong();
		assertEquals(204, noteRequest("DELETE", "/notes/" + noteA, null).statusCode());
		var trashedList = json(send(req("?noteId=" + noteA, token).GET()), 200);
		assertEquals(List.of(noteADirect, noteAUpload, sameNoteChild, fromUnlinkedSource).stream().map(UUID::toString).sorted().toList(),
				trashedList.valueStream().map(n -> n.path("id").asText()).sorted().toList());
		assertEquals(200, send(req("/" + noteADirect, token).GET()).statusCode());
		verifyContentAndSignedGet("/" + noteADirect, "image/png", data);
		assertEquals(200, post("/" + noteADirect + "/download-url", "").statusCode());
		assertEquals(quotaBeforeTrash, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		assertEquals(404, post("/uploads", JSON.writeValueAsString(
				new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, noteA))).statusCode());
		assertEquals(200, noteRequest("POST", "/trash/notes/" + noteA + "/restore", null).statusCode());
		UUID restoredLink = verifyRoundTrip(FileStorage.Category.COVER, "image/png", data, null, noteA, false);
		assertEquals(204, send(deleteFile("/" + restoredLink, token)).statusCode());
		assertEquals(quotaBeforeTrash, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());

		long retiredBytes = (long) data.length * 3 + pdf.length;
		assertEquals(204, noteRequest("DELETE", "/notes/" + noteA, null).statusCode());
		assertEquals(204, noteRequest("DELETE", "/trash/notes/" + noteA, noteA.toString()).statusCode());
		for (UUID retired : List.of(noteADirect, noteAUpload, sameNoteChild, fromUnlinkedSource)) {
			assertEquals(404, send(req("/" + retired, token).GET()).statusCode());
			assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, "reader/files/final/" + retired));
		}
		assertEquals(quotaBeforeTrash - retiredBytes, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM reader_files WHERE note_id IS NULL AND id IN (?,?,?,?)", Integer.class,
				noteADirect, noteAUpload, sameNoteChild, fromUnlinkedSource));
		JsonNode keptChild = json(send(req("/" + omittedNoteChild, token).GET()), 200);
		assertTrue(keptChild.path("sourceId").isNull());
		assertEquals(data.length, keptChild.path("size").asLong());
		verifyContentAndSignedGet("/" + omittedNoteChild, "image/png", data);
		for (UUID retired : List.of(noteADirect, noteAUpload, sameNoteChild, fromUnlinkedSource)) {
			db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP WHERE object_key=?", "reader/files/final/" + retired);
		}
		storage.clean();
		for (UUID retired : List.of(noteADirect, noteAUpload, sameNoteChild, fromUnlinkedSource)) {
			assertEquals(404, assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + retired))).statusCode());
		}

		var finalizingSpec = new FileStorage.Upload(FileStorage.Category.IMAGE, "image/png", data.length, sha, null, noteB);
		var reading = new CountDownLatch(1);
		UUID finalizingId;
		Instant lease;
		long quotaBeforeFinalizing = json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong();
		try (var pipe = new PipedOutputStream(); var input = new PipedInputStream(pipe) {
			@Override public byte[] readNBytes(int size) throws IOException {
				reading.countDown();
				return super.readNBytes(size);
			}
		}) {
			var active = CompletableFuture.supplyAsync(() -> {
				try { return storage.direct(owner, finalizingSpec, input); }
				catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
			});
			assertTrue(reading.await(10, TimeUnit.SECONDS));
			finalizingId = db.queryForObject("SELECT id FROM reader_files WHERE state='FINALIZING' AND note_id=?", UUID.class, noteB);
			lease = db.queryForObject("SELECT lease_until FROM reader_files WHERE id=?", Timestamp.class, finalizingId).toInstant();
			assertEquals(204, noteRequest("DELETE", "/notes/" + noteB, null).statusCode());
			assertEquals(204, noteRequest("DELETE", "/trash/notes/" + noteB, noteB.toString()).statusCode());
			pipe.write(data);
			pipe.close();
			var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> active.get(10, TimeUnit.SECONDS));
			assertEquals(404, ((ResponseStatusException) failure.getCause()).getStatusCode().value());
		}
		assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id IN (?,?)", Integer.class, finalizingId, noteBFile));
		assertEquals(quotaBeforeFinalizing - data.length, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		assertEquals(lease.plusSeconds(300), db.queryForObject("SELECT delete_after FROM file_deletions WHERE object_key=?", Timestamp.class,
				"reader/files/final/" + finalizingId).toInstant());
		db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP WHERE object_key=?", "reader/files/final/" + finalizingId);
		storage.clean();
		assertEquals(404, assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + finalizingId))).statusCode());

		UUID pendingNote = UUID.randomUUID();
		db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", pendingNote, owner, "pending");
		var pending = json(post("/uploads", JSON.writeValueAsString(
				new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, pendingNote))), 201);
		Instant expiry = db.queryForObject("SELECT expires_at FROM reader_files WHERE id=?", Timestamp.class, UUID.fromString(pending.path("id").asText())).toInstant();
		assertEquals(204, noteRequest("DELETE", "/notes/" + pendingNote, null).statusCode());
		assertEquals(204, noteRequest("DELETE", "/trash/notes/" + pendingNote, pendingNote.toString()).statusCode());
		assertEquals(404, post("/" + pending.path("id").asText() + "/complete", "").statusCode());
		assertEquals(expiry.plusSeconds(300), db.queryForObject("SELECT delete_after FROM file_deletions WHERE object_key=?", Timestamp.class,
				"reader/files/stage/" + pending.path("id").asText()).toInstant());

		assertEquals(204, send(deleteFile("/" + omittedNoteChild, token)).statusCode());
		storage.clean();
		return accountLinked;
	}
	private HttpResponse<String> noteRequest(String method, String path, String confirm) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create(base.replace("/files", path))).header("Authorization", "Bearer " + token);
		if (confirm != null) builder.header("X-Confirm-Delete", confirm);
		return send(builder.method(method, HttpRequest.BodyPublishers.noBody()));
	}

	private void verifyRetentionPurge(TrashPurge purge, UUID owner, FileStorage storage, S3Client client, JdbcTemplate db, byte[] data) throws Exception {
		UUID note = UUID.randomUUID();
		db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", note, owner, "retention");
		UUID file = verifyRoundTrip(FileStorage.Category.IMAGE, "image/png", data, null, note, true);
		assertEquals(204, noteRequest("DELETE", "/notes/" + note, null).statusCode());
		db.update("UPDATE notes SET deleted_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(31L * 24 * 60 * 60)), note);
		long quota = json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong();
		purge.purge();
		assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, note));
		assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id=?", Integer.class, file));
		String key = "reader/files/final/" + file;
		assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, key));
		assertEquals(quota - data.length, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		var preserved = db.queryForList("SELECT object_key, delete_after FROM file_deletions WHERE object_key<>?", key);
		Timestamp later = Timestamp.from(Instant.now().plusSeconds(3600));
		db.update("UPDATE file_deletions SET delete_after=? WHERE object_key<>?", later, key);
		db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP WHERE object_key=?", key);
		storage.clean();
		assertEquals(404, assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key(key))).statusCode());
		for (var row : preserved) db.update("UPDATE file_deletions SET delete_after=? WHERE object_key=?", row.get("delete_after"), row.get("object_key"));
	}
	private void verifyReserveNoteDeleteRace(UUID owner, FileStorage storage, JdbcTemplate db, byte[] data) throws Exception {
		List<String> baselineDeletions = db.queryForList("SELECT object_key FROM file_deletions", String.class);
		int baselineFiles = db.queryForObject("SELECT COUNT(*) FROM reader_files", Integer.class);
		String sha = FilePayload.sha256(data);
		var pool = Executors.newFixedThreadPool(2);
		try {
			for (int i = 0; i < 12; i++) {
				UUID raceNote = UUID.randomUUID();
				db.update("INSERT INTO notes(id, owner_user_id, content) VALUES (?, ?, ?)", raceNote, owner, "race-" + i);
				var barrier = new java.util.concurrent.CyclicBarrier(2);
				boolean direct = (i & 1) == 1;
				var reserveTask = pool.submit(() -> {
					barrier.await(10, TimeUnit.SECONDS);
					if (direct) {
						return send(req("?category=IMAGE&noteId=" + raceNote, token)
								.header("Content-Type", "image/png").header("X-Content-SHA256", sha)
								.POST(HttpRequest.BodyPublishers.ofByteArray(data)));
					}
					return post("/uploads", JSON.writeValueAsString(
							new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, raceNote)));
				});
				var deleteTask = pool.submit(() -> {
					barrier.await(10, TimeUnit.SECONDS);
					int trashed = noteRequest("DELETE", "/notes/" + raceNote, null).statusCode();
					int purged = noteRequest("DELETE", "/trash/notes/" + raceNote, raceNote.toString()).statusCode();
					return trashed == 204 && purged == 204 ? 1 : 0;
				});
				HttpResponse<String> res = reserveTask.get(15, TimeUnit.SECONDS);
				assertEquals(1, deleteTask.get(15, TimeUnit.SECONDS));
				int status = res.statusCode();
				assertTrue(status == 201 || status == 404, "Unexpected status " + status + ": " + res.body());
				assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, raceNote));
				assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM reader_files WHERE note_id=?", Integer.class, raceNote));
				if (status == 201) {
					UUID fileId = UUID.fromString(JSON.readTree(res.body()).path("id").asText());
					assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id=?", Integer.class, fileId));
					assertTrue(db.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, "reader/files/final/" + fileId) >= 1);
				} else {
					assertEquals(baselineFiles, db.queryForObject("SELECT COUNT(*) FROM reader_files", Integer.class));
				}
			}
		} finally {
			pool.shutdownNow();
		}
		var addedKeys = db.queryForList("SELECT object_key FROM file_deletions", String.class).stream()
				.filter(key -> !baselineDeletions.contains(key)).toList();
		for (String key : addedKeys) db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP WHERE object_key=?", key);
		storage.clean();
	}
	private void activeFinalization(UUID owner, FileCatalog files, FileStorage storage, JdbcTemplate db, byte[] data) throws Exception {
		var spec = new FileStorage.Upload(FileStorage.Category.THUMBNAIL, "image/png", data.length, FilePayload.sha256(data), null, null);
		var reading = new CountDownLatch(1);
		try (var pipe = new PipedOutputStream(); var input = new PipedInputStream(pipe) {
			@Override public byte[] readNBytes(int size) throws IOException {
				reading.countDown();
				return super.readNBytes(size);
			}
		}) {
			var active = CompletableFuture.supplyAsync(() -> {
				try { return storage.direct(owner, spec, input); }
				catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
			});
			assertTrue(reading.await(10, TimeUnit.SECONDS));
			var id = db.queryForObject("SELECT id FROM reader_files WHERE state='FINALIZING'", UUID.class);
			db.update("UPDATE reader_files SET expires_at=CURRENT_TIMESTAMP WHERE id=?", id);
			storage.clean();
			assertFalse(files.unreferenced("reader/files/final/" + id));
			pipe.write(data);
			pipe.close();
			assertEquals("READY", active.get(10, TimeUnit.SECONDS).state());
			storage.sweep(Instant.now().plusSeconds(1));
			verifyContentAndSignedGet("/" + id, "image/png", data);
			files.remove(owner, id);
		}
	}
	private void expiredSignature(UUID owner, FileCatalog files, S3Client client, S3Presigner signer, byte[] data) throws Exception {
		var worker = new FileStorage(client, signer, files, new MockEnvironment().withProperty("reader.files.bucket", BUCKET)
				.withProperty("reader.files.put-ttl-seconds", "1"));
		var link = worker.initiate(owner, new FileStorage.Upload(FileStorage.Category.IMAGE, "image/png", data.length, FilePayload.sha256(data), null, null));
		Thread.sleep(java.time.Duration.between(Instant.now(), link.expiresAt().plusMillis(500)));
		// Let MinIO reject the headers before the client starts writing the expired PUT body.
		var request = signedPut(JSON.valueToTree(link), data).expectContinue(true).timeout(java.time.Duration.ofSeconds(15)).build();
		try (var fresh = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
			assertEquals(403, fresh.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
		}
		var missing = assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/stage/" + link.id())));
		assertEquals(404, missing.statusCode());
		assertEquals(409, post("/" + link.id() + "/complete", "").statusCode());
		files.remove(owner, link.id());
	}
	private void latePut(UUID owner, FileCatalog files, S3Client client, S3Presigner signer, JdbcTemplate db, byte[] data) throws Exception {
		var worker = new FileStorage(client, signer, files, new MockEnvironment().withProperty("reader.files.bucket", BUCKET)
				.withProperty("reader.files.put-ttl-seconds", "30"));
		var link = worker.initiate(owner, new FileStorage.Upload(FileStorage.Category.IMAGE, "image/png", data.length, FilePayload.sha256(data), null, null));
		var uri = URI.create(link.url());
		try (var pipe = new PipedOutputStream(); var body = new PipedInputStream(pipe)) {
			var started = new CountDownLatch(1);
			var publisher = HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(() -> {
				started.countDown();
				return body;
			}), data.length);
			var put = HttpRequest.newBuilder(uri).expectContinue(true).header("Content-Type", "image/png").PUT(publisher).build();
			var response = http.sendAsync(put, HttpResponse.BodyHandlers.discarding());
			assertTrue(started.await(10, TimeUnit.SECONDS));
			pipe.write(data, 0, 1);
			pipe.flush();
			// Advance the persisted deadlines while the admitted HTTP request is still streaming.
			db.update("UPDATE reader_files SET expires_at=CURRENT_TIMESTAMP, lease_until=CURRENT_TIMESTAMP WHERE id=?", link.id());
			worker.clean();
			String stage = "reader/files/stage/" + link.id();
			assertFalse(files.unreferenced(stage));
			db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP WHERE object_key=?", stage);
			worker.clean();
			pipe.write(data, 1, data.length - 1);
			pipe.close();
			assertEquals(200, response.get(15, TimeUnit.SECONDS).statusCode());
			assertEquals(data.length, client.headObject(r -> r.bucket(BUCKET).key(stage)).contentLength());
			client.putObject(r -> r.bucket(BUCKET).key("unmanaged/" + link.id()), software.amazon.awssdk.core.sync.RequestBody.fromBytes(data));
			worker.sweep(Instant.now().plusSeconds(1));
			assertEquals(data.length, client.headObject(r -> r.bucket(BUCKET).key("unmanaged/" + link.id())).contentLength());
			assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key(stage)));
		}
	}
	private int direct(byte[] data, String digest) throws Exception {
		return send(req("?category=IMAGE", token).header("Content-Type", "image/png").header("X-Content-SHA256", digest)
				.POST(HttpRequest.BodyPublishers.ofByteArray(data))).statusCode();
	}
	private int put(JsonNode link, byte[] bytes) throws Exception {
		return send(signedPut(link, bytes)).statusCode();
	}
	private HttpRequest.Builder signedPut(JsonNode link, byte[] bytes) {
		var request = HttpRequest.newBuilder(URI.create(link.path("url").asText())).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
		link.path("signedHeaders").properties().forEach(h -> {
			if (!h.getKey().equalsIgnoreCase("host") && !h.getKey().equalsIgnoreCase("content-length")) request.header(h.getKey(), h.getValue().get(0).asText());
		});
		return request;
	}
	private HttpRequest.Builder req(String path, String bearer) {
		return HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + bearer);
	}
	private HttpRequest.Builder deleteFile(String path, String bearer) {
		String id = path.startsWith("/") ? path.substring(1) : path;
		return req("/" + id, bearer).header("X-Confirm-Delete", id).DELETE();
	}
	private void verifyDeleteConfirmation(String upload) throws Exception {
		String id = json(post("/uploads", upload), 201).path("id").asText();
		long used = json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong();
		var missing = send(req("/" + id, token).DELETE());
		assertConfirmation(missing, 428, "Precondition Required", "Confirm the permanent deletion with the X-Confirm-Delete header.");
		assertEquals(200, send(req("/" + id, token).GET()).statusCode());
		assertEquals(used, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		var wrong = send(req("/" + id, token).header("X-Confirm-Delete", UUID.randomUUID().toString()).DELETE());
		assertConfirmation(wrong, 412, "Precondition Failed", "The deletion confirmation does not match or has expired.");
		assertEquals(200, send(req("/" + id, token).GET()).statusCode());
		assertEquals(204, send(req("/" + id, token).header("X-Confirm-Delete", id.toUpperCase(Locale.ROOT)).DELETE()).statusCode());
		assertEquals(404, send(deleteFile("/" + id, token)).statusCode());
		var off = send(HttpRequest.newBuilder(URI.create(base.replace("/files", "/me"))).header("Authorization", "Bearer " + token)
				.header("Content-Type", "application/json").method("PATCH", HttpRequest.BodyPublishers.ofString("{\"noStressMode\":false}")));
		assertFalse(json(off, 200).path("noStressMode").asBoolean());
		String open = json(post("/uploads", upload), 201).path("id").asText();
		assertEquals(204, send(req("/" + open, token).DELETE()).statusCode());
		String kept = json(post("/uploads", upload), 201).path("id").asText();
		long keptQuota = json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong();
		var mismatch = send(req("/" + kept, token).header("X-Confirm-Delete", UUID.randomUUID().toString()).DELETE());
		assertConfirmation(mismatch, 412, "Precondition Failed", "The deletion confirmation does not match or has expired.");
		assertEquals(200, send(req("/" + kept, token).GET()).statusCode());
		assertEquals(keptQuota, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
		assertEquals(204, send(req("/" + kept, token).DELETE()).statusCode());
		assertTrue(json(send(HttpRequest.newBuilder(URI.create(base.replace("/files", "/me"))).header("Authorization", "Bearer " + token)
				.header("Content-Type", "application/json").method("PATCH", HttpRequest.BodyPublishers.ofString("{\"noStressMode\":true}"))), 200).path("noStressMode").asBoolean());
	}
	private void assertConfirmation(HttpResponse<String> response, int status, String title, String detail) {
		assertEquals(status, response.statusCode(), response.body());
		assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"), response.body());
		assertTrue(response.body().contains("\"type\":\"about:blank\""), response.body());
		assertTrue(response.body().contains("\"title\":\"" + title + "\""), response.body());
		assertTrue(response.body().contains("\"detail\":\"" + detail + "\""), response.body());
		assertFalse(response.body().toLowerCase(Locale.ROOT).contains("sign-in"), response.body());
	}
	private HttpResponse<String> post(String path, String body) throws Exception {
		return send(req(path, token).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
	}
	private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
		return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
	private JsonNode json(HttpResponse<String> response, int expected) {
		assertEquals(expected, response.statusCode());
		return JSON.readTree(response.body());
	}
	private void verifyQueryValidation(UUID id, UUID noteId, byte[] data, String sha) throws Exception {
		assertFalse(json(send(req("", token).GET()), 200).isEmpty());
		assertEquals(1, json(send(req("?noteId=" + noteId, token).GET()), 200).size());
		for (String badListQuery : List.of("?=1", "?noteId", "?noteId=", "?noteId=&noteId=" + UUID.randomUUID(),
				"?noteId=" + noteId + "&noteId=" + noteId, "?noteId=bad", "?noteId=%00", "?other=1",
				"?noteId=" + noteId + "&")) {
			var res = send(req(badListQuery, token).GET());
			assertEquals(400, res.statusCode(), badListQuery);
			assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("application/problem+json"), badListQuery);
		}
		assertEquals("400", rawQueryStatus("GET", "?noteId=%ZZ", null, null, null));
		for (String badUploadQuery : List.of("", "?=1", "?category", "?category=", "?category=BOGUS",
				"?category=IMAGE&category=COVER", "?category=IMAGE&sourceId=", "?category=IMAGE&sourceId=bad",
				"?category=IMAGE&sourceId=" + id + "&sourceId=" + id, "?category=IMAGE&noteId=",
				"?category=IMAGE&noteId=&noteId=" + UUID.randomUUID(),
				"?category=IMAGE&noteId=" + noteId + "&noteId=" + noteId, "?category=IMAGE&extra=1")) {
			var res = send(req(badUploadQuery, token).header("Content-Type", "image/png")
					.header("X-Content-SHA256", sha).POST(HttpRequest.BodyPublishers.ofByteArray(data)));
			assertEquals(400, res.statusCode(), badUploadQuery);
			assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("application/problem+json"), badUploadQuery);
		}
		assertEquals("400", rawQueryStatus("POST", "?category=%ZZ", "image/png", sha, data));
	}
	private String rawQueryStatus(String method, String query, String contentType, String sha, byte[] body) throws IOException {
		URI endpoint = URI.create(base);
		var req = new StringBuilder().append(method).append(' ').append(endpoint.getRawPath()).append(query).append(" HTTP/1.1\r\n")
				.append("Host: ").append(endpoint.getHost()).append(':').append(endpoint.getPort()).append("\r\n")
				.append("Authorization: Bearer ").append(token).append("\r\n");
		if (contentType != null) req.append("Content-Type: ").append(contentType).append("\r\n");
		if (sha != null) req.append("X-Content-SHA256: ").append(sha).append("\r\n");
		if (body != null) req.append("Content-Length: ").append(body.length).append("\r\n");
		req.append("Connection: close\r\n\r\n");
		try (var socket = new Socket()) {
			socket.connect(new InetSocketAddress(endpoint.getHost(), endpoint.getPort()), 5_000);
			socket.setSoTimeout(5_000);
			var out = socket.getOutputStream();
			out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
			if (body != null) out.write(body);
			out.flush();
			String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
			assertTrue(response.contains("application/problem+json"), response);
			return response.split("\r\n", 2)[0].split(" ", 3)[1];
		}
	}
	private void verifyOpenApiSchemas(JsonNode apiDoc,
			UUID unlinkedId, UUID linkedId, UUID noteId, byte[] data, String sha) throws Exception {
		JsonNode metadataSchema = apiDoc.path("components").path("schemas").path("Metadata");
		JsonNode uploadSchema = apiDoc.path("components").path("schemas").path("Upload");
		for (String field : List.of("sourceId", "noteId")) {
			for (JsonNode schema : List.of(metadataSchema, uploadSchema)) {
				JsonNode prop = schema.path("properties").path(field);
				assertEquals(List.of("string", "null"), prop.path("type").valueStream().map(JsonNode::asText).toList());
				assertEquals("uuid", prop.path("format").asText());
			}
		}
		assertEquals(List.of("category", "id", "mediaType", "noteId", "sha256", "size", "sourceId", "state"),
				metadataSchema.path("required").valueStream().map(JsonNode::asText).sorted().toList());
		assertEquals(List.of("category", "mediaType", "sha256", "size"),
				uploadSchema.path("required").valueStream().map(JsonNode::asText).sorted().toList());
		assertEquals("^[0-9a-f]{64}$", metadataSchema.path("properties").path("sha256").path("pattern").asText());
		assertEquals("^[0-9a-f]{64}$", uploadSchema.path("properties").path("sha256").path("pattern").asText());
		assertTrue(apiDoc.path("paths").path("/api/files/{id}").path("delete").path("parameters").valueStream()
				.anyMatch(parameter -> "X-Confirm-Delete".equals(parameter.path("name").asText())));

		JsonNode listResponseSchema = mediaSchema(apiDoc.path("paths").path("/api/files").path("get").path("responses").path("200"));
		JsonNode getResponseSchema = mediaSchema(apiDoc.path("paths").path("/api/files/{id}").path("get").path("responses").path("200"));
		JsonNode uploadRequestSchema = mediaSchema(apiDoc.path("paths").path("/api/files/uploads").path("post").path("requestBody"));

		// Real HTTP Metadata responses (null links and UUID links, item and list) must validate under JSON Schema 2020-12.
		assertSchema(apiDoc, getResponseSchema, json(send(req("/" + unlinkedId, token).GET()), 200), true);
		assertSchema(apiDoc, getResponseSchema, json(send(req("/" + linkedId, token).GET()), 200), true);
		assertSchema(apiDoc, listResponseSchema, json(send(req("", token).GET()), 200), true);
		var childMeta = json(send(req("?category=THUMBNAIL&sourceId=" + unlinkedId + "&noteId=" + noteId, token)
				.header("Content-Type", "image/png").header("X-Content-SHA256", sha)
				.POST(HttpRequest.BodyPublishers.ofByteArray(data))), 201);
		assertSchema(apiDoc, metadataSchema, childMeta, true);
		assertEquals(204, send(deleteFile("/" + childMeta.path("id").asText(), token)).statusCode());

		// Valid Upload payloads (omitted, null, and UUID links) must satisfy Upload schema and succeed over HTTP.
		for (String validBody : List.of(
				String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":%d,\"sha256\":\"%s\"}", data.length, sha),
				JSON.writeValueAsString(new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null, null)),
				JSON.writeValueAsString(new FileStorage.Upload(FileStorage.Category.THUMBNAIL, "image/png", data.length, sha, unlinkedId, noteId)))) {
			assertSchema(apiDoc, uploadRequestSchema, JSON.readTree(validBody), true);
			var created = json(post("/uploads", validBody), 201);
			assertEquals(204, send(deleteFile("/" + created.path("id").asText(), token)).statusCode());
		}

		// Negative Upload payloads ({} and missing required fields) must fail Draft 2020-12 schema AND HTTP 400.
		for (String invalidBody : List.of(
				"{}",
				String.format("{\"mediaType\":\"image/png\",\"size\":%d,\"sha256\":\"%s\"}", data.length, sha),
				String.format("{\"category\":\"COVER\",\"size\":%d,\"sha256\":\"%s\"}", data.length, sha),
				String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"sha256\":\"%s\"}", sha),
				String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":%d}", data.length),
				String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":0,\"sha256\":\"%s\"}", sha))) {
			assertSchema(apiDoc, uploadRequestSchema, JSON.readTree(invalidBody), false);
			var res = post("/uploads", invalidBody);
			assertEquals(400, res.statusCode(), invalidBody);
			assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("application/problem+json"), invalidBody);
		}
		for (String badUuidBody : List.of(
				String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":%d,\"sha256\":\"%s\",\"sourceId\":\"not-a-uuid\"}", data.length, sha),
				String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":%d,\"sha256\":\"%s\",\"noteId\":\"not-a-uuid\"}", data.length, sha))) {
			var res = post("/uploads", badUuidBody);
			assertEquals(400, res.statusCode(), badUuidBody);
			assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("application/problem+json"), badUuidBody);
		}
		for (String badSha : List.of("a".repeat(63), "a".repeat(65), sha.toUpperCase(java.util.Locale.ROOT), "z" + sha, sha + "z")) {
			String badUpload = String.format("{\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":%d,\"sha256\":\"%s\"}", data.length, badSha);
			String badMetadata = String.format(
					"{\"id\":\"%s\",\"category\":\"COVER\",\"mediaType\":\"image/png\",\"size\":%d,\"sha256\":\"%s\",\"sourceId\":null,\"noteId\":null,\"state\":\"READY\"}",
					unlinkedId, data.length, badSha);
			assertSchema(apiDoc, uploadRequestSchema, JSON.readTree(badUpload), false);
			assertSchema(apiDoc, metadataSchema, JSON.readTree(badMetadata), false);
			var res = post("/uploads", badUpload);
			assertEquals(400, res.statusCode(), badSha);
			assertTrue(res.headers().firstValue("Content-Type").orElse("").contains("application/problem+json"), badSha);
		}
	}
	private static JsonNode mediaSchema(JsonNode message) {
		JsonNode content = message.path("content");
		return (content.has("application/json") ? content.path("application/json") : content.path("*/*")).path("schema");
	}
	private static void assertSchema(JsonNode apiDoc, JsonNode schema, JsonNode instance, boolean valid) {
		ObjectNode root = ((ObjectNode) schema).deepCopy();
		root.set("components", apiDoc.required("components"));
		var validator = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(root);
		var errors = validator.validate(instance);
		assertEquals(valid, errors.isEmpty(), () -> schema + " " + instance + " " + errors);
	}
	private static byte[] sampleImage(String format, int width, int height) throws IOException {
		var out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), format, out);
		return out.toByteArray();
	}
	private static byte[] samplePdf() throws IOException {
		try (var pdf = new PDDocument(); var out = new ByteArrayOutputStream()) {
			pdf.addPage(new PDPage());
			pdf.save(out);
			return out.toByteArray();
		}
	}
	private static final class S3Proxy implements AutoCloseable {
		final AtomicBoolean failFinalWrite = new AtomicBoolean();
		final AtomicBoolean writeOrphanOnFail = new AtomicBoolean();
		private final String targetHost;
		private final int targetPort;
		private final java.util.concurrent.ExecutorService executor = Executors.newCachedThreadPool();
		private HttpServer server;

		S3Proxy(String targetHost, int targetPort) {
			this.targetHost = targetHost;
			this.targetPort = targetPort;
		}
		void start() throws IOException {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
			server.setExecutor(executor);
			server.createContext("/", this::handle);
			server.start();
		}
		String endpoint() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
		@Override public void close() {
			if (server != null) server.stop(0);
			executor.shutdownNow();
		}
		private void handle(HttpExchange exchange) throws IOException {
			String method = exchange.getRequestMethod();
			String path = exchange.getRequestURI().getRawPath();
			String query = exchange.getRequestURI().getRawQuery();
			String target = query == null ? path : path + "?" + query;
			byte[] requestBody = exchange.getRequestBody().readAllBytes();
			if (failFinalWrite.get() && "PUT".equalsIgnoreCase(method) && path.contains("/reader/files/final/")) {
				if (writeOrphanOnFail.get()) forward(method, target, exchange.getRequestHeaders(), requestBody);
				byte[] err = "<Error><Code>ServiceUnavailable</Code><Message>Injected write failure</Message></Error>".getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("Content-Type", "application/xml");
				exchange.sendResponseHeaders(503, err.length);
				try (var out = exchange.getResponseBody()) { out.write(err); }
				return;
			}
			Forwarded response = forward(method, target, exchange.getRequestHeaders(), requestBody);
			response.headers().forEach((k, values) -> values.forEach(v -> exchange.getResponseHeaders().add(k, v)));
			if ("HEAD".equalsIgnoreCase(method) || response.status() == 204 || response.status() == 304 || response.body().length == 0) {
				exchange.sendResponseHeaders(response.status(), -1);
			} else {
				exchange.sendResponseHeaders(response.status(), response.body().length);
				try (var out = exchange.getResponseBody()) { out.write(response.body()); }
			}
		}
		private Forwarded forward(String method, String target, com.sun.net.httpserver.Headers headers, byte[] body) throws IOException {
			var req = new StringBuilder().append(method).append(' ').append(target).append(" HTTP/1.0\r\n");
			headers.forEach((name, values) -> {
				String lower = name.toLowerCase(java.util.Locale.ROOT);
				if (!lower.equals("connection") && !lower.equals("expect") && !lower.equals("transfer-encoding") && !lower.equals("content-length")) {
					for (String value : values) req.append(name).append(": ").append(value).append("\r\n");
				}
			});
			if (body.length > 0 || "PUT".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method)) {
				req.append("Content-Length: ").append(body.length).append("\r\n");
			}
			req.append("Connection: close\r\n\r\n");
			byte[] raw;
			try (var socket = new Socket()) {
				socket.connect(new InetSocketAddress(targetHost, targetPort), 10_000);
				socket.setSoTimeout(30_000);
				var out = socket.getOutputStream();
				out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
				if (body.length > 0) out.write(body);
				out.flush();
				raw = socket.getInputStream().readAllBytes();
			}
			int sep = indexOfHeaderEnd(raw);
			String[] lines = new String(raw, 0, sep, StandardCharsets.ISO_8859_1).split("\r\n");
			int status = Integer.parseInt(lines[0].split(" ", 3)[1]);
			var responseHeaders = new HashMap<String, List<String>>();
			for (int i = 1; i < lines.length; i++) {
				int colon = lines[i].indexOf(':');
				if (colon > 0) {
					String name = lines[i].substring(0, colon).trim();
					String lower = name.toLowerCase(java.util.Locale.ROOT);
					if (!lower.equals("connection") && !lower.equals("transfer-encoding")
							&& (!lower.equals("content-length") || "HEAD".equalsIgnoreCase(method))) {
						responseHeaders.computeIfAbsent(name, ignored -> new ArrayList<>()).add(lines[i].substring(colon + 1).trim());
					}
				}
			}
			return new Forwarded(status, responseHeaders, Arrays.copyOfRange(raw, sep + 4, raw.length));
		}
		private static int indexOfHeaderEnd(byte[] raw) throws IOException {
			for (int i = 0; i <= raw.length - 4; i++) {
				if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') return i;
			}
			throw new IOException("Malformed S3 response");
		}
		private record Forwarded(int status, Map<String, List<String>> headers, byte[] body) {}
	}
}
