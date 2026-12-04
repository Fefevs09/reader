package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;

class ProductRateLimitTest {
	@Test
	void attemptsAreLimitedBeforePasswordWork() throws Exception {
		try (var app = new SpringApplicationBuilder(ReaderApplication.class).initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("rate-test", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:rate-test", "reader.auth.attempts-per-minute", "2")))).run()) {
			int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			var client = HttpClient.newHttpClient();
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
					.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"nobody@example.test\",\"password\":\"wrong\"}")).build();
			assertEquals(401, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
			assertEquals(401, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
			var limited = client.send(request, HttpResponse.BodyHandlers.ofString());
			assertEquals(429, limited.statusCode());
			assertEquals("60", limited.headers().firstValue("Retry-After").orElse(""));
			assertTrue(limited.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
		}
	}
}
