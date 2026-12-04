package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = "spring.datasource.url=jdbc:h2:mem:health-test")
class ReaderHealthIntegrationTest {

	@LocalServerPort
	private int port;

	@Autowired
	private Environment environment;

	private final HttpClient httpClient = HttpClient.newHttpClient();

	@Test
	void healthIsUpWithoutDetailsAndIsTheOnlyExposedManagementEndpoint() throws Exception {
		assertEquals("127.0.0.1", environment.getProperty("server.address"));

		HttpResponse<String> healthResponse = get("/actuator/health");

		assertEquals(200, healthResponse.statusCode());
		assertEquals("{\"status\":\"UP\"}", healthResponse.body());
		assertFalse(healthResponse.body().contains("components"));
		assertFalse(healthResponse.body().contains("details"));

		assertEquals(404, get("/actuator").statusCode());
		assertEquals(404, get("/actuator/info").statusCode());
		assertEquals(404, get("/actuator/metrics").statusCode());
		assertEquals("{\"status\":\"UP\"}", get("/actuator/health/liveness").body());
		assertEquals("{\"status\":\"UP\"}", get("/actuator/health/readiness").body());
		assertEquals(404, get("/v3/api-docs").statusCode());
		assertEquals(404, get("/v3/api-docs.yaml").statusCode());
		assertEquals(404, get("/v3/api-docs/swagger-config").statusCode());
		assertEquals(404, get("/swagger-ui/index.html").statusCode());
	}

	private HttpResponse<String> get(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + port + path))
				.GET()
				.build();
		return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
	}
}
