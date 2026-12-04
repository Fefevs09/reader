package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class EmailAuthIntegrationTest {
	record Delivery(String email, String purpose, String token) {}
	static final class FakeDelivery implements ChallengeDelivery {
		final List<Delivery> sent = new CopyOnWriteArrayList<>();
		final JdbcTemplate jdbc;
		final AtomicInteger attempts = new AtomicInteger();
		volatile boolean fail;
		FakeDelivery(JdbcTemplate jdbc) { this.jdbc = jdbc; }
		@Override public void send(String email, String purpose, String token) {
			attempts.incrementAndGet();
			if (fail) throw new IllegalStateException("synthetic-secret-email-failure");
			try {
				String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
				if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE token_hash=?", Integer.class, hash) != 1) throw new IllegalStateException("Challenge not committed");
			} catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
			sent.add(new Delivery(email, purpose, token));
		}
		String await(int count) throws InterruptedException {
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
			while (sent.size() < count && System.nanoTime() < deadline) Thread.sleep(20);
			assertTrue(sent.size() >= count, "expected fake delivery");
			return sent.get(count - 1).token();
		}
	}
	@TestConfiguration(proxyBeanMethods = false)
	static class FakeConfig {
		@Bean @Primary FakeDelivery fakeDelivery(JdbcTemplate jdbc) { return new FakeDelivery(jdbc); }
	}
	private final HttpClient client = HttpClient.newHttpClient();
	private final JsonMapper json = JsonMapper.builder().build();
	private int port;

	@Test
	void registrationVerificationAndResetUseOneTimeChallenges(CapturedOutput output) throws Exception {
		try (var app = new SpringApplicationBuilder(ReaderApplication.class, FakeConfig.class).initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("email-test", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:email-test", "reader.auth.attempts-per-minute", "200")))).run()) {
			port = ((WebServerApplicationContext) app).getWebServer().getPort();
			var jdbc = app.getBean(JdbcTemplate.class);
			var fake = app.getBean(FakeDelivery.class);
			var registered = post("/api/auth/register", "{\"email\":\"Alice@Example.test\"}", null);
			assertEquals(202, registered.statusCode());
			assertEquals("", registered.body());
			String first = fake.await(1);
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE email=? AND password_hash IS NOT NULL", Integer.class, "alice@example.test"));
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE token_hash=?", Integer.class, first));
			assertEquals(202, post("/api/auth/email-verification/resend", "{\"email\":\"alice@example.test\"}", null).statusCode());
			String sibling = fake.await(2);
			assertNotEquals(first, sibling);
			assertEquals(400, post("/api/auth/password-reset/confirm", "{\"token\":\"" + first + "\",\"newPassword\":\"new-password\"}", null).statusCode());
			assertEquals(204, post("/api/auth/email-verification/confirm", "{\"token\":\"" + first + "\",\"password\":\"first-password\"}", null).statusCode());
			var existing = post("/api/auth/register", "{\"email\":\"alice@example.test\"}", null);
			assertEquals(registered.statusCode(), existing.statusCode());
			assertEquals(registered.body(), existing.body());
			assertEquals(400, post("/api/auth/email-verification/confirm", "{\"token\":\"" + sibling + "\",\"password\":\"other-password\"}", null).statusCode());
			var login = post("/api/auth/login", "{\"email\":\"alice@example.test\",\"password\":\"first-password\"}", null);
			assertEquals(200, login.statusCode());
			var tokens = json.readTree(login.body());
			String access = tokens.path("accessToken").asText();
			String refresh = tokens.path("refreshToken").asText();
			var absent = post("/api/auth/password-reset/request", "{\"email\":\"unknown@example.test\"}", null);
			assertEquals(202, absent.statusCode());
			assertEquals(registered.body(), absent.body());
			assertEquals(202, post("/api/auth/password-reset/request", "{\"email\":\"alice@example.test\"}", null).statusCode());
			String expired = fake.await(3);
			jdbc.update("UPDATE auth_challenges SET expires_at=? WHERE token_hash=?", Timestamp.from(Instant.now().minusSeconds(1)), digest(expired));
			assertEquals(400, post("/api/auth/password-reset/confirm", "{\"token\":\"" + expired + "\",\"newPassword\":\"second-password\"}", null).statusCode());
			assertEquals(202, post("/api/auth/password-reset/request", "{\"email\":\"alice@example.test\"}", null).statusCode());
			String reset = fake.await(4);
			assertEquals(202, post("/api/auth/password-reset/request", "{\"email\":\"alice@example.test\"}", null).statusCode());
			String resetSibling = fake.await(5);
			assertEquals(204, post("/api/auth/password-reset/confirm", "{\"token\":\"" + reset + "\",\"newPassword\":\"second-password\"}", null).statusCode());
			assertEquals(400, post("/api/auth/password-reset/confirm", "{\"token\":\"" + resetSibling + "\",\"newPassword\":\"third-password\"}", null).statusCode());
			assertEquals(400, post("/api/auth/password-reset/confirm", "{\"token\":\"" + reset + "\",\"newPassword\":\"third-password\"}", null).statusCode());
			assertEquals(401, get("/api/me", access).statusCode());
			assertEquals(401, post("/api/auth/refresh", "{\"refreshToken\":\"" + refresh + "\"}", null).statusCode());
			assertEquals(401, post("/api/auth/login", "{\"email\":\"alice@example.test\",\"password\":\"first-password\"}", null).statusCode());
			assertEquals(200, post("/api/auth/login", "{\"email\":\"alice@example.test\",\"password\":\"second-password\"}", null).statusCode());
			assertEquals(202, post("/api/auth/register", "{\"email\":\"expired@example.test\"}", null).statusCode());
			String expiredVerification = fake.await(6);
			jdbc.update("UPDATE auth_challenges SET expires_at=? WHERE token_hash=?", Timestamp.from(Instant.now().minusSeconds(1)), digest(expiredVerification));
			assertEquals(400, post("/api/auth/email-verification/confirm", "{\"token\":\"" + expiredVerification + "\",\"password\":\"first-password\"}", null).statusCode());
			UUID googleOnly = UUID.randomUUID();
			jdbc.update("INSERT INTO reader_users(id,email,email_verified) VALUES(?,?,?)", googleOnly, "google@example.test", true);
			int before = fake.sent.size();
			assertEquals(202, post("/api/auth/password-reset/request", "{\"email\":\"google@example.test\"}", null).statusCode());
			assertEquals(before, fake.sent.size());
			String forged = "x".repeat(43);
			jdbc.update("INSERT INTO auth_challenges(id,user_id,purpose,token_hash,expires_at) VALUES(?,?,?,?,?)", UUID.randomUUID(), googleOnly, "PASSWORD_RESET", digest(forged), Timestamp.from(Instant.now().plusSeconds(60)));
			assertEquals(400, post("/api/auth/password-reset/confirm", "{\"token\":\"" + forged + "\",\"newPassword\":\"another-password\"}", null).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=? AND password_hash IS NOT NULL", Integer.class, googleOnly));
			fake.fail = true;
			int attemptsBefore = fake.attempts.get();
			var failure = post("/api/auth/register", "{\"email\":\"new@example.test\"}", null);
			assertEquals(202, failure.statusCode());
			assertEquals(absent.body(), failure.body());
			assertFalse(failure.body().contains("synthetic"));
			long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
			while ((fake.attempts.get() == attemptsBefore || !output.toString().contains("email.delivery.failed")) && System.nanoTime() < waitUntil) Thread.sleep(20);
			assertTrue(fake.attempts.get() > attemptsBefore);
			assertTrue(output.toString().contains("email.delivery.failed"));
			assertFalse(output.toString().contains("synthetic-secret-email-failure"));
			assertFalse(output.toString().contains("alice@example.test"));
			assertFalse(output.toString().contains(first));
			fake.fail = false;
			assertEquals(202, post("/api/auth/email-verification/resend", "{\"email\":\"new@example.test\"}", null).statusCode());
			String recovered = fake.await(7);
			assertEquals(204, post("/api/auth/email-verification/confirm", "{\"token\":\"" + recovered + "\",\"password\":\"recovered-password\"}", null).statusCode());
			assertTrue(fake.sent.stream().allMatch(d -> !registered.body().contains(d.token())));
			verifyConcurrentPasswordChange(app.getBean(ProductSessions.class), jdbc);
		}
	}

	private void verifyConcurrentPasswordChange(ProductSessions sessions, JdbcTemplate jdbc) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID userId = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users(id,email,password_hash,email_verified) VALUES(?,?,?,?)", userId, "race@example.test", encoder.encode("old-password"), true);
		try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
			connection.setAutoCommit(false);
			try (var lock = connection.prepareStatement("SELECT id FROM reader_users WHERE id=? FOR UPDATE")) {
				lock.setObject(1, userId);
				lock.executeQuery().close();
			}
			var login = CompletableFuture.supplyAsync(() -> sessions.login("race@example.test", "old-password"));
			boolean blocked = false;
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
			while (System.nanoTime() < deadline) {
				Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL AND EXECUTING_STATEMENT LIKE '%reader_users%FOR UPDATE%'", Integer.class);
				if (count != null && count > 0) { blocked = true; break; }
				Thread.sleep(50);
			}
			assertTrue(blocked, "login must reach the user lock after checking the old hash");
			try (var update = connection.prepareStatement("UPDATE reader_users SET password_hash=? WHERE id=?")) {
				update.setString(1, encoder.encode("new-password"));
				update.setObject(2, userId);
				update.executeUpdate();
			}
			connection.commit();
			assertEquals(null, login.get(30, TimeUnit.SECONDS));
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE user_id=?", Integer.class, userId));
		}
	}

	private HttpResponse<String> post(String path, String body, String token) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Content-Type", "application/json");
		if (token != null) request.header("Authorization", "Bearer " + token);
		return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}
	private HttpResponse<String> get(String path, String token) throws Exception {
		return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
	}
	private String digest(String value) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII))); }
}
