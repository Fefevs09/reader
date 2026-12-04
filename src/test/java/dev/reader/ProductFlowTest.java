package dev.reader;

import java.util.Map;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariDataSource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class ProductFlowTest {
	@Test
	void productAuthenticationAndOwnership() throws Exception {
		try (var app = new SpringApplicationBuilder(ReaderApplication.class).profiles("docs").initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("product-test", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:product-flow", "reader.auth.username", "operator", "reader.auth.password", "operator-pass")))).run()) {
			ProductFlowAssertions.verify(((WebServerApplicationContext) app).getWebServer().getPort(), app.getBean(JdbcTemplate.class));
			int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			String basic = "Basic " + Base64.getEncoder().encodeToString("operator:operator-pass".getBytes(StandardCharsets.UTF_8));
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs")).header("Authorization", basic).GET().build();
			assertEquals(200, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
			var token = app.getBean(ProductSessions.class).login("bob-product@example.test", "bob-pass");
			((HikariDataSource) app.getBean(DataSource.class)).close();
			var offline = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/me"))
					.header("Authorization", "Bearer " + token.accessToken()).GET().build();
			var unavailable = HttpClient.newHttpClient().send(offline, HttpResponse.BodyHandlers.ofString());
			assertEquals(503, unavailable.statusCode());
			assertEquals("application/problem+json", unavailable.headers().firstValue("Content-Type").orElse(""));
		}
	}
}
