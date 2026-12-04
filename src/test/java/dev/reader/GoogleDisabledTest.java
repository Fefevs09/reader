package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class GoogleDisabledTest {
	@Test
	void unconfiguredGoogleReturnsControlledUnavailable() throws Exception {
		try (var app = new SpringApplicationBuilder(ReaderApplication.class).initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("disabled-google", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:disabled-google", "reader.google.client-id", "")))).run()) {
			int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/google/challenge"))
					.POST(HttpRequest.BodyPublishers.noBody()).build();
			var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
			assertEquals(503, response.statusCode());
			assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
			String token = "x".repeat(43);
			var jdbc = app.getBean(JdbcTemplate.class);
			jdbc.update("INSERT INTO auth_challenges(id,purpose,token_hash,expires_at,pending_email,pending_subject) VALUES(?,?,?,?,?,?)",
					UUID.randomUUID(), "GOOGLE_EMAIL_CONFIRMATION", EmailChallenges.digest(token), Timestamp.from(Instant.now().plusSeconds(60)), "pending@example.test", "subject");
			var confirm = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/google/email-confirmation"))
					.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + token + "\"}")).build();
			var denied = HttpClient.newHttpClient().send(confirm, HttpResponse.BodyHandlers.ofString());
			assertEquals(503, denied.statusCode());
			assertTrue(denied.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
			assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE token_hash=? AND consumed_at IS NULL", Integer.class, EmailChallenges.digest(token)));
		}
	}
}
