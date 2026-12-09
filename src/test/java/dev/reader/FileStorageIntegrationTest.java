package dev.reader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import org.springframework.mock.env.MockEnvironment;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
				.waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000))) {
			s3.start();
			var props = new HashMap<>(database);
			props.putAll(Map.of("reader.files.enabled", true, "reader.files.endpoint", "http://" + s3.getHost() + ":" + s3.getMappedPort(9000),
					"reader.files.access-key", "reader-test", "reader.files.secret-key", "reader-test-secret", "reader.files.bucket", BUCKET,
					"reader.files.quota-bytes", 512, "reader.files.cleanup-ms", 3600000, "server.port", 0));
			props.put("reader.files.public-endpoint", "http://127.0.0.1:" + s3.getMappedPort(9000));
			props.put("reader.auth.username", "docs-reader");
			props.put("reader.auth.password", "test-docs-password");
			try (var app = new SpringApplicationBuilder(ReaderApplication.class).profiles("docs").initializers(ctx ->
					ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("storage-it", props))).run()) {
				var db = app.getBean(JdbcTemplate.class);
				var client = app.getBean(S3Client.class);
				client.createBucket(b -> b.bucket(BUCKET));
				var storage = app.getBean(FileStorage.class);
				var files = app.getBean(FileCatalog.class);
				var sessions = app.getBean(ProductSessions.class);
				base = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort() + "/api/files";
				var docs = HttpRequest.newBuilder(URI.create(base.replace("/api/files", "/v3/api-docs"))).header("Authorization",
						"Basic " + java.util.Base64.getEncoder().encodeToString("docs-reader:test-docs-password".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
				var paths = json(send(docs.GET()), 200).path("paths");
				assertTrue(paths.has("/api/files/uploads"));
				assertTrue(paths.path("/api/files/{id}/content").path("get").path("responses").path("200").path("content").has("image/png"));
				UUID owner = UUID.randomUUID(), other = UUID.randomUUID();
				for (UUID id : List.of(owner, other)) db.update("INSERT INTO reader_users(id,email) VALUES(?,?)", id, id + "@example.test");
				token = sessions.issue(owner).accessToken();
				String foreign = sessions.issue(other).accessToken();
				var image = new ByteArrayOutputStream();
				ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", image);
				byte[] data = image.toByteArray();
				String sha = FilePayload.sha256(data);
				String upload = JSON.writeValueAsString(new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, null));
				var reservation = json(post("/uploads", upload), 201);
				assertEquals("127.0.0.1", URI.create(reservation.path("url").asText()).getHost());
				assertTrue(reservation.path("signedHeaders").has("content-length"));
				assertTrue(reservation.path("signedHeaders").has("content-type"));
				assertEquals(403, put(reservation, new byte[data.length - 1]));
				String path = "/" + reservation.path("id").asText();
				UUID id = UUID.fromString(path.substring(1));
				assertTrue(json(post(path + "/download-url", ""), 409).path("detail").asText().contains("upload state"));
				assertEquals(200, put(reservation, data));
				assertEquals("READY", json(post(path + "/complete", ""), 200).path("state").asText());
				assertFalse(files.unreferenced("reader/files/final/" + id));
				assertFalse(files.unreferenced("reader/files/stage/" + id));
				byte[] corrupt = data.clone();
				corrupt[10] ^= 1;
				assertEquals(200, put(reservation, corrupt));
				storage.clean();
				var content = http.send(req(path + "/content", token).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
				assertArrayEquals(data, content.body());
				assertEquals("private, no-store", content.headers().firstValue("Cache-Control").orElseThrow());
				var get = json(post(path + "/download-url", ""), 200);
				var signed = http.send(HttpRequest.newBuilder(URI.create(get.path("url").asText())).build(), HttpResponse.BodyHandlers.ofByteArray());
				assertEquals(200, signed.statusCode());
				assertArrayEquals(data, signed.body());
				assertEquals("attachment", signed.headers().firstValue("Content-Disposition").orElseThrow());
				assertEquals("private, no-store", signed.headers().firstValue("Cache-Control").orElseThrow());
				var unsigned = URI.create(get.path("url").asText().split("\\?", 2)[0]);
				assertEquals(403, send(HttpRequest.newBuilder(unsigned).GET()).statusCode());
				activeFinalization(owner, files, storage, db, data);
				latePut(owner, files, client, app.getBean(S3Presigner.class), db, data);
				expiredSignature(owner, files, client, app.getBean(S3Presigner.class), data);
				for (String endpoint : List.of(path, path + "/content")) assertEquals(404, send(req(endpoint, foreign).GET()).statusCode());
				for (String endpoint : List.of(path + "/complete", path + "/download-url")) assertEquals(404, send(req(endpoint, foreign).POST(HttpRequest.BodyPublishers.noBody())).statusCode());
				assertEquals(404, send(req(path, foreign).DELETE()).statusCode());
				var source = new FileStorage.Upload(FileStorage.Category.COVER, "image/png", data.length, sha, id);
				assertEquals(404, send(req("/uploads", foreign).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(source)))).statusCode());
				assertEquals(0, json(send(req("", foreign).GET()), 200).size());
				assertEquals(0, json(send(req("/quota", foreign).GET()), 200).path("usedBytes").asLong());
				var related = json(post("/uploads", JSON.writeValueAsString(source)), 201);
				assertEquals(204, send(req("/" + related.path("id").asText(), token).DELETE()).statusCode());
				assertEquals(201, direct(data, sha));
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
				var responses = new ArrayList<CompletableFuture<HttpResponse<String>>>();
				for (int i = 0; i < 2; i++) responses.add(http.sendAsync(req("/uploads", token).header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(upload.replace("\"size\":" + data.length, "\"size\":300"))).build(), HttpResponse.BodyHandlers.ofString()));
				var attempts = responses.stream().map(CompletableFuture::join).toList();
				assertEquals(List.of(201,409), attempts.stream().map(HttpResponse::statusCode).sorted().toList());
				String pending = json(attempts.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow(), 201).path("id").asText();
				db.update("UPDATE reader_files SET lease_until=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1)), UUID.fromString(pending));
				storage.clean();
				assertEquals(404, send(req("/" + pending, token).GET()).statusCode());
				assertEquals(2 * data.length, json(send(req("/quota", token).GET()), 200).path("usedBytes").asLong());
				assertEquals(204, send(req(path, token).DELETE()).statusCode());
				assertEquals(204, send(HttpRequest.newBuilder(URI.create(base.replace("/files", "/me"))).header("Authorization", "Bearer " + token).DELETE()).statusCode());
				assertTrue(db.queryForObject("SELECT COUNT(*) FROM file_deletions", Integer.class) > 0);
				// A worker pointed at an unavailable bucket must retain its durable jobs.
				var unavailable = new FileStorage(client, app.getBean(S3Presigner.class), files,
						new MockEnvironment().withProperty("reader.files.bucket", "missing-test-bucket"));
				assertThrows(S3Exception.class, unavailable::clean);
				assertTrue(files.due().contains("reader/files/final/" + id));
				storage.clean();
				assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/final/" + id)));
				assertEquals(200, put(reservation, data));
				db.update("UPDATE file_deletions SET delete_after=CURRENT_TIMESTAMP");
				storage.clean();
				assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM file_deletions", Integer.class));
				assertThrows(S3Exception.class, () -> client.headObject(r -> r.bucket(BUCKET).key("reader/files/stage/" + id)));
			}
		}
	}
	private void activeFinalization(UUID owner, FileCatalog files, FileStorage storage, JdbcTemplate db, byte[] data) throws Exception {
		var spec = new FileStorage.Upload(FileStorage.Category.THUMBNAIL, "image/png", data.length, FilePayload.sha256(data), null);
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
			assertEquals(200, send(req("/" + id + "/content", token).GET()).statusCode());
			files.remove(owner, id);
		}
	}
	private void expiredSignature(UUID owner, FileCatalog files, S3Client client, S3Presigner signer, byte[] data) throws Exception {
		var worker = new FileStorage(client, signer, files, new MockEnvironment().withProperty("reader.files.bucket", BUCKET)
				.withProperty("reader.files.put-ttl-seconds", "1"));
		var link = worker.initiate(owner, new FileStorage.Upload(FileStorage.Category.IMAGE, "image/png", data.length, FilePayload.sha256(data), null));
		Thread.sleep(java.time.Duration.between(Instant.now(), link.expiresAt().plusMillis(500)));
		assertEquals(403, put(JSON.valueToTree(link), data));
		assertEquals(409, post("/" + link.id() + "/complete", "").statusCode());
		files.remove(owner, link.id());
	}
	private void latePut(UUID owner, FileCatalog files, S3Client client, S3Presigner signer, JdbcTemplate db, byte[] data) throws Exception {
		var worker = new FileStorage(client, signer, files, new MockEnvironment().withProperty("reader.files.bucket", BUCKET)
				.withProperty("reader.files.put-ttl-seconds", "30"));
		var link = worker.initiate(owner, new FileStorage.Upload(FileStorage.Category.IMAGE, "image/png", data.length, FilePayload.sha256(data), null));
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
		var request = HttpRequest.newBuilder(URI.create(link.path("url").asText())).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
		link.path("signedHeaders").properties().forEach(h -> {
			if (!h.getKey().equalsIgnoreCase("host") && !h.getKey().equalsIgnoreCase("content-length")) request.header(h.getKey(), h.getValue().get(0).asText());
		});
		return send(request).statusCode();
	}
	private HttpRequest.Builder req(String path, String bearer) {
		return HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + bearer);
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
}
