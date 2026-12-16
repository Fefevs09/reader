package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class PostgresNotesIT {
	@Test
	void postgresNotesAndReadinessUseRealDatabase(CapturedOutput output) throws Exception {
		try (var db = new PostgreSQLContainer("postgres:18.7-bookworm")) {
			db.start();
			String databaseUrl = db.getJdbcUrl();
			SchemaMigrationAssertions.verify(databaseUrl, db.getUsername(), db.getPassword());
			FolderSnapshotAssertions.verify(new org.springframework.jdbc.datasource.DriverManagerDataSource(databaseUrl, db.getUsername(), db.getPassword()));
			try (var product = new SpringApplicationBuilder(ReaderApplication.class).profiles("postgres").initializers(ctx -> {
					ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("product-postgres", Map.of(
							"server.port", "0", "spring.datasource.url", databaseUrl, "spring.datasource.username", db.getUsername(),
							"spring.datasource.password", db.getPassword(), "reader.auth.username", "operator", "reader.auth.password", "operator-pass",
							"reader.notes.versions.max-history", "2")));
					AccountLockBoundaryOverride.install(ctx);
				}).run()) {
				NoteLifecycleAssertions.verify(((WebServerApplicationContext) product).getWebServer().getPort(), product.getBean(JdbcTemplate.class), product.getBean(TrashPurge.class));
				NoteLifecycleAssertions.verifyPostgresRaces(((WebServerApplicationContext) product).getWebServer().getPort(), product.getBean(JdbcTemplate.class), product.getBean(TrashPurge.class));
				ProductFlowAssertions.verify(((WebServerApplicationContext) product).getWebServer().getPort(), product.getBean(JdbcTemplate.class));
				FolderFlowAssertions.verify(((WebServerApplicationContext) product).getWebServer().getPort(),
						product.getBean(JdbcTemplate.class), product.getBean(ProductSessions.class));
				var tokens = product.getBean(ProductSessions.class).login("bob-product@example.test", "bob-pass");
				((HikariDataSource) product.getBean(DataSource.class)).close();
				int productPort = ((WebServerApplicationContext) product).getWebServer().getPort();
				var protectedRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + productPort + "/api/me"))
						.header("Authorization", "Bearer " + tokens.accessToken()).GET().build();
				var unavailable = HttpClient.newHttpClient().send(protectedRequest, HttpResponse.BodyHandlers.ofString());
				assertEquals(503, unavailable.statusCode());
				assertTrue(unavailable.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
			}
			int beforeGrace = countUnconfirmed(output.toString());
			try (var future = new SpringApplicationBuilder(ReaderApplication.class).profiles("postgres").initializers(ctx -> {
					ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("grace-future", Map.of(
							"server.port", "0", "spring.datasource.url", databaseUrl, "spring.datasource.username", db.getUsername(),
							"spring.datasource.password", db.getPassword(), "reader.auth.username", "operator", "reader.auth.password", "operator-pass",
							"reader.account.delete-confirmation-grace-until", java.time.Instant.now().plus(2, java.time.temporal.ChronoUnit.DAYS).toString())));
					AccountLockBoundaryOverride.install(ctx);
				}).run()) {
				int port = ((WebServerApplicationContext) future).getWebServer().getPort();
				var jdbc = future.getBean(JdbcTemplate.class);
				NoteLifecycleAssertions.assertStaleDuringGrace(port, jdbc);
				assertEquals(beforeGrace, countUnconfirmed(output.toString()));
				String[] identity = NoteLifecycleAssertions.assertOpenGrace(port, jdbc);
				String log = output.toString();
				assertEquals(beforeGrace + 1, countUnconfirmed(log));
				int event = log.indexOf("account.delete.unconfirmed");
				String window = log.substring(Math.max(0, event - 400), Math.min(log.length(), event + 400));
				assertFalse(window.contains(identity[0]));
				assertFalse(window.contains(identity[1]));
			}
			try (var past = new SpringApplicationBuilder(ReaderApplication.class).profiles("postgres").initializers(ctx ->
					ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("grace-past", Map.of(
							"server.port", "0", "spring.datasource.url", databaseUrl, "spring.datasource.username", db.getUsername(),
							"spring.datasource.password", db.getPassword(), "reader.auth.username", "operator", "reader.auth.password", "operator-pass",
							"reader.account.delete-confirmation-grace-until", java.time.Instant.now().minus(1, java.time.temporal.ChronoUnit.DAYS).toString())))).run()) {
				NoteLifecycleAssertions.assertClosedGrace(((WebServerApplicationContext) past).getWebServer().getPort(), past.getBean(JdbcTemplate.class));
			}
			try (var app = new SpringApplicationBuilder(ReaderApplication.class).profiles("postgres", "legacy").initializers(ctx ->
					ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("postgres-it", Map.of(
							"server.port", "0", "spring.datasource.url", db.getJdbcUrl(), "spring.datasource.username", db.getUsername(),
							"spring.datasource.password", db.getPassword(), "spring.datasource.hikari.connection-timeout", "1000",
							"reader.auth.username", "alice", "reader.auth.password", "test-password")))).run()) {
				int port = ((WebServerApplicationContext) app).getWebServer().getPort();
				var client = HttpClient.newHttpClient();
				assertEquals(1, app.getBean(JdbcTemplate.class).queryForObject("select count(*) from flyway_schema_history where version='1' and success", Integer.class));
				var created = request(client, port, "POST", "/api/notes", "{\"content\":\"café 🌱\"}", true);
				assertEquals(201, created.statusCode());
				assertEquals(created.body(), request(client, port, "GET", created.headers().firstValue("Location").orElseThrow(), null, true).body());
				assertEquals(1, app.getBean(JdbcTemplate.class).queryForObject("select count(*) from notes where owner='alice'", Integer.class));
				NoteLifecycleAssertions.verifyLegacy(port, app.getBean(JdbcTemplate.class), "alice", "test-password");
				try (var other = new SpringApplicationBuilder(ReaderApplication.class).profiles("postgres", "legacy").initializers(ctx ->
						ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("other-account", Map.of(
								"server.port", "0", "spring.datasource.url", db.getJdbcUrl(), "spring.datasource.username", db.getUsername(),
								"spring.datasource.password", db.getPassword(), "reader.auth.username", "bob", "reader.auth.password", "test-password")))).run()) {
					int otherPort = ((WebServerApplicationContext) other).getWebServer().getPort();
					var otherRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + otherPort + created.headers().firstValue("Location").orElseThrow()))
							.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("bob:test-password".getBytes(StandardCharsets.UTF_8))).GET().build();
					assertEquals(404, client.send(otherRequest, HttpResponse.BodyHandlers.ofString()).statusCode());
				}
				var invalid = request(client, port, "POST", "/api/notes", "{\"content\":42}", true);
				assertEquals(400, invalid.statusCode());
				assertTrue(invalid.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
				assertEquals(200, request(client, port, "GET", "/actuator/health/readiness", null, false).statusCode());
				db.stop();
				int logStart = output.toString().length();
				assertEquals(200, request(client, port, "GET", "/actuator/health/liveness", null, false).statusCode());
				var readiness = request(client, port, "GET", "/actuator/health/readiness", null, false);
				assertEquals(503, readiness.statusCode());
				assertEquals("{\"status\":\"DOWN\"}", readiness.body());
				var unavailable = request(client, port, "GET", created.headers().firstValue("Location").orElseThrow(), null, true);
				assertEquals(503, unavailable.statusCode());
				assertTrue(unavailable.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
				assertFalse(unavailable.body().contains("Exception"));
				String logs = output.toString().substring(logStart);
				assertTrue(logs.contains("DataSourceHealthIndicator") || logs.contains("ProxyConnection"), "Database failure must emit a diagnostic log");
				assertFalse(logs.contains(db.getPassword()));
				assertFalse(logs.contains(databaseUrl));
				int diagnosticCount = 0;
				for (String line : logs.lines().filter(s -> s.startsWith("{")).toList()) {
					var entry = JsonMapper.builder().build().readTree(line);
					String logger = entry.path("log").path("logger").asText();
					if (logger.contains("ProxyConnection") || logger.contains("DataSourceHealthIndicator")) {
						diagnosticCount++;
						assertTrue(entry.path("error").path("type").asText().endsWith("Exception"));
					}
					assertFalse(entry.has("message"), line);
					assertFalse(entry.path("error").has("message"), line);
					assertFalse(entry.path("error").has("stack_trace"), line);
				}
				assertTrue(diagnosticCount > 0, "The captured ECS log must include the database failure class");
			}
		}
	}

	private static int countUnconfirmed(String log) {
		int found = 0;
		for (int from = 0; (from = log.indexOf("account.delete.unconfirmed", from)) >= 0; from++) found++;
		return found;
	}

	private HttpResponse<String> request(HttpClient client, int port, String method, String path, String body, boolean auth) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (auth) builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("alice:test-password".getBytes(StandardCharsets.UTF_8)));
		if (body != null) builder.header("Content-Type", "application/json");
		return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}
}
