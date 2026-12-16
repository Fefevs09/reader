package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import tools.jackson.databind.json.JsonMapper;

class DocsIntegrationTest {
	@Test
	void docsAreOptInAuthenticatedAndDescribeProductRoutes() throws Exception {
		try (var context = new SpringApplicationBuilder(ReaderApplication.class).profiles("docs").initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("docs-test", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:docs", "reader.auth.username", "alice", "reader.auth.password", "test-password")))).run()) {
			int port = ((WebServerApplicationContext) context).getWebServer().getPort();
			var client = HttpClient.newHttpClient();
			for (String path : new String[] {"/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config", "/swagger-ui/index.html"}) {
				assertEquals(401, get(client, port, path, false).statusCode(), path);
				assertEquals(200, get(client, port, path, true).statusCode(), path);
			}
			String json = get(client, port, "/v3/api-docs", true).body();
			var api = JsonMapper.builder().build().readTree(json);
			assertTrue(json.contains("/api/notes"));
			assertTrue(json.contains("basicAuth"));
			assertFalse(json.contains("/actuator"));
			assertFalse(json.contains("test-password"));
			assertEquals(29, api.path("paths").size());
			assertFalse(api.path("paths").has("/api/files"));
			var paths = api.path("paths");
			assertTrue(paths.path("/api/notes/{id}").has("put"));
			assertTrue(paths.path("/api/notes/{id}/versions").path("get").has("parameters"));
			assertTrue(paths.path("/api/notes/{id}/versions/{version}").path("get").path("responses").has("404"));
			assertTrue(paths.path("/api/notes/{id}/versions/{version}/restore").path("post").path("responses").has("200"));
			assertTrue(paths.path("/api/notes/{id}").path("delete").path("responses").has("204"));
			assertTrue(paths.path("/api/trash").path("get").path("responses").has("200"));
			assertTrue(paths.path("/api/trash").path("delete").path("parameters").valueStream()
					.anyMatch(parameter -> "X-Confirm-Delete".equals(parameter.path("name").asText())));
			assertTrue(paths.path("/api/trash/empty-token").path("post").path("responses").has("200"));
			assertTrue(paths.path("/api/trash/notes/{id}/restore").path("post").path("responses").has("200"));
			assertTrue(paths.path("/api/trash/notes/{id}").path("delete").path("parameters").valueStream()
					.anyMatch(parameter -> "X-Confirm-Delete".equals(parameter.path("name").asText())));
			assertTrue(paths.path("/api/trash/folders/{id}/restore").path("post").path("responses").has("200"));
			assertTrue(paths.path("/api/trash/folders/{id}/restore").path("post").path("responses").has("409"));
			assertTrue(paths.path("/api/trash/folders/{id}").path("delete").path("parameters").valueStream()
					.anyMatch(parameter -> "X-Confirm-Delete".equals(parameter.path("name").asText())));
			assertFalse(paths.path("/api/folders/{id}").path("delete").path("responses").has("409"));
			assertTrue(paths.path("/api/folders").path("get").path("responses").path("200")
					.path("content").path("application/json").path("schema").path("$ref").asText().endsWith("/FolderPageResponse"));
			assertTrue(paths.path("/api/folders").path("get").path("parameters").isArray());
			assertEquals(3, paths.path("/api/folders").path("get").path("parameters").size());
			assertTrue(paths.path("/api/folders/{id}/position").path("put").has("requestBody"));
			assertTrue(paths.path("/api/folders").path("post").path("responses").has("201"));
			assertTrue(paths.path("/api/folders/{id}").path("delete").path("responses").has("204"));
			assertTrue(paths.path("/api/folders/{id}/parent").path("put").has("requestBody"));
			assertTrue(paths.path("/api/folders/{id}/parent").path("put").path("responses").has("409"));
			for (String[] endpoint : new String[][] {{"/api/folders", "get"}, {"/api/folders", "post"},
					{"/api/folders/{id}", "get"}, {"/api/folders/{id}", "patch"}, {"/api/folders/{id}", "delete"},
					{"/api/folders/{id}/parent", "put"}, {"/api/folders/{id}/position", "put"}}) {
				var operation = paths.path(endpoint[0]).path(endpoint[1]);
				var unauthorized = operation.path("responses").path("401");
				assertTrue(unauthorized.path("content").path("application/problem+json").path("schema")
						.path("$ref").asText().endsWith("/ProblemDetail"), endpoint[0] + " " + endpoint[1]);
				assertTrue(unauthorized.path("headers").has("WWW-Authenticate"), endpoint[0] + " " + endpoint[1]);
				for (String status : new String[] {"400", "404", "409", "415", "500"}) {
					var response = operation.path("responses").path(status);
					if (response.isMissingNode()) continue;
					assertTrue(response.path("content").path("application/problem+json").path("schema")
							.path("$ref").asText().endsWith("/ProblemDetail"), endpoint[0] + " " + endpoint[1] + " " + status);
				}
			}
			var schemas = api.path("components").path("schemas");
			assertTrue(schemas.path("MoveFolderRequest").path("required")
					.valueStream().anyMatch(property -> "parentId".equals(property.asText())));
			for (String schema : new String[] {"FolderResponse", "CreateFolderRequest", "MoveFolderRequest"}) {
				assertTrue(schemas.path(schema).path("properties").path("parentId").path("type")
						.valueStream().anyMatch(type -> "null".equals(type.asText())), schema);
			}
			for (String schema : new String[] {"CreateFolderRequest"}) {
				assertTrue(schemas.path(schema).path("required").valueStream().anyMatch(property -> "name".equals(property.asText())), schema);
			}
			assertTrue(schemas.path("UpdateFolderRequest").path("properties").has("name"));
			assertEquals(1, schemas.path("UpdateFolderRequest").path("minProperties").asInt());
			for (String schema : new String[] {"CreateFolderRequest", "UpdateFolderRequest", "MoveFolderRequest", "ReorderFolderRequest"}) {
				assertFalse(schemas.path(schema).path("additionalProperties").asBoolean(true), schema);
			}
			assertTrue(schemas.path("ReorderFolderRequest").path("required").valueStream().anyMatch(property -> "position".equals(property.asText())));
			assertEquals("array", schemas.path("FolderPageResponse").path("properties").path("items").path("type").asText());
			for (String field : new String[] {"id", "name", "parentId", "color", "icon", "position"}) {
				assertTrue(schemas.path("FolderResponse").path("properties").has(field), field);
			}
			assertTrue(api.path("paths").has("/api/auth/login"));
			assertTrue(api.path("paths").path("/api/auth/register").path("post").path("responses").has("202"));
			assertTrue(api.path("paths").path("/api/auth/email-verification/confirm").path("post").path("responses").has("204"));
			assertTrue(api.path("paths").path("/api/auth/password-reset/confirm").path("post").path("responses").has("204"));
			assertTrue(api.path("paths").path("/api/auth/google").path("post").path("responses").has("202"));
			assertTrue(api.path("paths").path("/api/auth/google/email-confirmation").path("post").path("responses").has("200"));
			assertTrue(api.path("paths").path("/api/auth/google/challenge").path("post").path("responses").has("503"));
			assertTrue(api.path("paths").path("/api/notes").path("post").path("requestBody").toString().contains("NoteRequest"));
			assertTrue(api.path("paths").path("/api/notes/{id}").path("put").path("requestBody").toString().contains("NoteRequest"));
			assertEquals("string", api.path("components").path("schemas").path("NoteRequest").path("properties").path("content").path("type").asText());
			for (String field : new String[] {"id", "content", "createdAt", "updatedAt", "version"}) {
				assertTrue(api.path("components").path("schemas").path("NoteResponse").path("properties").has(field), field);
			}
			assertEquals("boolean", api.path("components").path("schemas").path("ProfileView").path("properties").path("noStressMode").path("type").asText());
			assertTrue(paths.path("/api/me").path("delete").path("parameters").valueStream()
					.anyMatch(parameter -> "X-Confirm-Delete".equals(parameter.path("name").asText())));
			String config = get(client, port, "/v3/api-docs/swagger-config", true).body();
			assertFalse(config.contains("validator.swagger.io"));
			assertFalse(config.contains("\"persistAuthorization\":true"));
			assertTrue(api.path("info").path("description").asText().contains("405"));
			assertTrue(api.path("info").path("description").asText().contains("Allow"));
			var initializer = get(client, port, "/swagger-ui/swagger-initializer.js", true);
			assertEquals(200, initializer.statusCode());
			assertFalse(initializer.body().contains("petstore.swagger.io"));
		}
	}

	@Test
	void foldersControllerIsExcludedFromLegacyProfile() throws Exception {
		try (var context = new SpringApplicationBuilder(ReaderApplication.class).profiles("legacy").initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("legacy-folders-test", Map.of(
						"reader.files.enabled", true, "server.port", "0", "spring.datasource.url", "jdbc:h2:mem:legacy-folders", "reader.auth.username", "alice", "reader.auth.password", "test-password")))).run()) {
			assertTrue(context.getBeansOfType(FoldersController.class).isEmpty());
			assertTrue(context.getBeansOfType(FilesController.class).isEmpty());
			assertTrue(context.getBeansOfType(NoteVersionsController.class).isEmpty());
			int port = ((WebServerApplicationContext) context).getWebServer().getPort();
			var client = HttpClient.newHttpClient();
			var created = send(client, port, "POST", "/api/notes", "{\"content\":\"legacy docs\"}");
			assertEquals(201, created.statusCode());
			String location = created.headers().firstValue("Location").orElseThrow();
			assertEquals(404, send(client, port, "GET", location + "/versions", null).statusCode());
			assertEquals(404, send(client, port, "GET", location + "/versions/1", null).statusCode());
			assertEquals(403, send(client, port, "POST", location + "/versions/1/restore", null).statusCode());
			assertEquals("legacy docs", context.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
					.queryForObject("SELECT content FROM notes WHERE owner=?", String.class, "alice"));
			assertEquals(1, context.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
					.queryForObject("SELECT version FROM notes WHERE owner=?", Integer.class, "alice"));
		}
	}

	private HttpResponse<String> get(HttpClient client, int port, String path, boolean auth) throws Exception {
		return send(client, port, "GET", path, auth ? "Basic " + Base64.getEncoder().encodeToString("alice:test-password".getBytes(StandardCharsets.UTF_8)) : null, null);
	}

	private HttpResponse<String> send(HttpClient client, int port, String method, String path, String body) throws Exception {
		return send(client, port, method, path, "Basic " + Base64.getEncoder().encodeToString("alice:test-password".getBytes(StandardCharsets.UTF_8)), body);
	}

	private HttpResponse<String> send(HttpClient client, int port, String method, String path, String authorization, String body) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (authorization != null) builder.header("Authorization", authorization);
		if (body != null) builder.header("Content-Type", "application/json");
		return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}
}
