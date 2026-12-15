package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class NotesIntegrationTest {
	@TempDir
	Path temporaryDirectory;
	private final HttpClient client = HttpClient.newHttpClient();
	private int port;

	@Test
	void notesAreProtectedValidatedAndPersistAcrossRestartsAndAccounts() throws Exception {
		String database = "jdbc:h2:file:" + temporaryDirectory.resolve("notes");
		String location;
		String body;
		try (var app = start(database, "alice", "first-password")) {
			int originalCount = app.getBean(JdbcTemplate.class).queryForObject("select count(*) from notes", Integer.class);
			for (String duplicate : new String[] {"{\"content\":\"first\",\"content\":\"second\"}", "{\"content\":\"ok\",\"extra\":1,\"extra\":2}", "{\"content\":\"ok\",\"extra\":{\"x\":1,\"x\":2}}"}) {
				var response = request("POST", "/api/notes", duplicate, "alice", "first-password");
				assertEquals(400, response.statusCode());
				assertProblem(response, 400);
			}
			assertEquals(originalCount, app.getBean(JdbcTemplate.class).queryForObject("select count(*) from notes", Integer.class));
			var extra = request("POST", "/api/notes", "{\"content\":\"kept\",\"extra\":\"ignored\"}", "alice", "first-password");
			assertEquals(201, extra.statusCode());
			assertFalse(extra.body().contains("extra"));
			assertEquals(200, request("GET", "/actuator/health", null, null, null).statusCode());
			assertProblem(request("GET", "/api/folders", null, "alice", "first-password"), 404);
			var anonymous = request("GET", "/api/notes/" + UUID.randomUUID(), null, null, null);
			assertEquals(401, anonymous.statusCode());
			assertProblem(anonymous, 401);
			var invalidAuth = request("POST", "/api/notes", "{}", "alice", "wrong");
			var xhrAuth = request("POST", "/api/notes", "{}", "alice", "wrong", "application/json", "application/json", true);
			for (var response : List.of(anonymous, invalidAuth, xhrAuth)) {
				assertEquals(401, response.statusCode());
				assertProblem(response, 401);
				assertEquals("Basic realm=\"Reader\"", response.headers().firstValue("WWW-Authenticate").orElse(""));
				assertEquals(anonymous.body(), response.body());
			}
			var created = request("POST", "/api/notes", "{\"content\":\"  Hello, Reader!  \"}", "alice", "first-password");
			assertEquals(201, created.statusCode());
			location = created.headers().firstValue("Location").orElseThrow();
			assertTrue(location.matches("/api/notes/[0-9a-f-]{36}"));
			body = created.body();
			assertTrue(body.contains("  Hello, Reader!  "));
			assertEquals(body, request("GET", location, null, "alice", "first-password").body());
			for (String invalid : new String[] {"{}", "{\"content\":null}", "{\"content\":42}", "{\"content\":true}", "{\"content\":[]}", "{\"content\":{}}", "{\"content\":\"  \"}", "{", "{\"content\":\"" + "a".repeat(10001) + "\"}"}) {
				var invalidResponse = request("POST", "/api/notes", invalid, "alice", "first-password");
				assertEquals(400, invalidResponse.statusCode());
				assertProblem(invalidResponse, 400);
			}
			assertEquals(400, request("POST", "/api/notes", "{\"content\":\"nul\\u0000content\"}", "alice", "first-password").statusCode());
			for (String invalidUnicode : new String[] {"\\ud800", "\\udc00", "\\ud800x", "\\ud800\\ud800"}) {
				var response = request("POST", "/api/notes", "{\"content\":\"left" + invalidUnicode + "right\"}", "alice", "first-password");
				assertEquals(400, response.statusCode());
				assertProblem(response, 400);
			}
			var unicode = request("POST", "/api/notes", "{\"content\":\"café \\ud83c\\udf31\"}", "alice", "first-password");
			assertEquals(201, unicode.statusCode());
			assertEquals(unicode.body(), request("GET", unicode.headers().firstValue("Location").orElseThrow(), null, "alice", "first-password").body());
			var csrf = request("PUT", location, "{}", "alice", "first-password");
			assertEquals(403, csrf.statusCode());
			assertProblem(csrf, 403);
			assertEquals(400, request("GET", "/api/notes/not-a-uuid", null, "alice", "first-password").statusCode());
			assertEquals(400, request("GET", "/api/notes/1-1-1-1-1", null, "alice", "first-password").statusCode());
			var missing = request("GET", "/api/notes/" + UUID.randomUUID(), null, "alice", "first-password");
			assertEquals(404, missing.statusCode());
			assertProblem(missing, 404);
			var maximum = request("POST", "/api/notes", "{\"content\":\"" + "x".repeat(10000) + "\"}", "alice", "first-password");
			assertEquals(201, maximum.statusCode());
			var unsupported = request("POST", "/api/notes", "content=x", "alice", "first-password", "application/x-www-form-urlencoded");
			assertEquals(415, unsupported.statusCode());
			assertProblem(unsupported, 415);
			assertTrue(unsupported.headers().firstValue("Accept").orElse("").contains("application/json"));
			var methodNotAllowed = request("GET", "/api/notes", null, "alice", "first-password");
			assertEquals(405, methodNotAllowed.statusCode());
			assertProblem(methodNotAllowed, 405);
			assertTrue(methodNotAllowed.headers().firstValue("Allow").orElse("").contains("POST"));
			var notAcceptable = request("GET", location, null, "alice", "first-password", null, "text/plain");
			assertEquals(406, notAcceptable.statusCode());
			assertProblem(notAcceptable, 406);
		}
		try (var app = start(database, "alice", "changed-password")) {
			assertEquals(401, request("GET", location, null, "alice", "first-password").statusCode());
			var fetched = request("GET", location, null, "alice", "changed-password");
			assertEquals(200, fetched.statusCode());
			assertEquals(body, fetched.body());
		}
		try (var app = start(database, "bob", "another-password")) {
			var other = request("GET", location, null, "bob", "another-password");
			assertEquals(404, other.statusCode());
			assertFalse(other.body().contains("Hello, Reader"));
		}
		try (var app = start(database, "", "")) {
			assertEquals(200, request("GET", "/actuator/health", null, null, null).statusCode());
			assertEquals(401, request("GET", location, null, "alice", "changed-password").statusCode());
		}
	}

	@Test
	void unexpectedServerFailuresReturnGenericProblemDetails() throws Exception {
		try (var app = start("jdbc:h2:mem:problem-test", "alice", "test-password")) {
			app.getBean(JdbcTemplate.class).execute("ALTER TABLE notes RENAME TO unavailable_notes");
			var response = request("GET", "/api/notes/" + UUID.randomUUID(), null, "alice", "test-password");
			assertEquals(500, response.statusCode());
			assertProblem(response, 500);
			assertTrue(response.body().contains("An unexpected error occurred."));
			assertFalse(response.body().contains("notes"));
		}
	}

	private ConfigurableApplicationContext start(String database, String username, String password) {
		var app = new SpringApplicationBuilder(ReaderApplication.class).profiles("legacy").initializers(context ->
				context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("integration-test", Map.of(
				"server.port", "0", "spring.datasource.url", database,
				"reader.auth.username", username, "reader.auth.password", password)))).run();
		port = ((WebServerApplicationContext) app).getWebServer().getPort();
		return app;
	}

	private HttpResponse<String> request(String method, String path, String body, String username, String password) throws Exception {
		return request(method, path, body, username, password, "application/json");
	}

	private HttpResponse<String> request(String method, String path, String body, String username, String password, String contentType) throws Exception {
		return request(method, path, body, username, password, contentType, "application/json");
	}

	private HttpResponse<String> request(String method, String path, String body, String username, String password, String contentType, String accept) throws Exception {
		return request(method, path, body, username, password, contentType, accept, false);
	}

	private HttpResponse<String> request(String method, String path, String body, String username, String password, String contentType, String accept, boolean xhr) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (xhr) builder.header("X-Requested-With", "XMLHttpRequest");
		if (username != null) {
			String basic = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
			builder.header("Authorization", "Basic " + basic);
		}
		if (body != null) builder.header("Content-Type", contentType);
		if (accept != null) builder.header("Accept", accept);
		builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private void assertProblem(HttpResponse<String> response, int expectedStatus) {
		assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"), response.body());
		assertTrue(response.body().contains("\"type\":\"about:blank\""), response.body());
		assertTrue(response.body().contains("\"status\":" + expectedStatus), response.body());
	}
}
