package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class GoogleAuthIntegrationTest {
	private static String jwksUrl;
	private static final String CLIENT = "synthetic-client";
	private final HttpClient http = HttpClient.newHttpClient();
	private final JsonMapper json = JsonMapper.builder().build();
	private int port;
	private RSAKey key;

	@TestConfiguration(proxyBeanMethods = false)
	static class LocalJwks {
		@Bean @Primary JwtDecoder testGoogleDecoder() { return NimbusJwtDecoder.withJwkSetUri(jwksUrl).build(); }
	}

	@Test
	void signedTokensNoncesAndEmailProofUseLocalKeys(CapturedOutput output) throws Exception {
		key = new RSAKeyGenerator(2048).keyID("local-key").generate();
		RSAKey wrong = new RSAKeyGenerator(2048).keyID("local-key").generate();
		var requests = new AtomicInteger();
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/keys", exchange -> {
			requests.incrementAndGet();
			byte[] data = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, data.length);
			try (var out = exchange.getResponseBody()) { out.write(data); }
		});
		server.start();
		jwksUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/keys";
		try (var app = new SpringApplicationBuilder(ReaderApplication.class, LocalJwks.class, EmailAuthIntegrationTest.FakeConfig.class).initializers(ctx ->
				ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("google-test", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:google-test", "reader.google.client-id", CLIENT,
						"reader.auth.attempts-per-minute", "500")))).run()) {
			port = ((WebServerApplicationContext) app).getWebServer().getPort();
			var jdbc = app.getBean(JdbcTemplate.class);
			var fake = app.getBean(EmailAuthIntegrationTest.FakeDelivery.class);
			assertEquals(0, requests.get());
			String nonce = nonce();
			assertEquals(400, confirm(nonce).statusCode());
			assertEquals(401, google("not-a-jwt").statusCode());
			assertEquals(401, google(token(key, null, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			assertEquals(401, google(multipleAudience(nonce, null)).statusCode());
			assertEquals(401, google(multipleAudience(nonce, "other-client")).statusCode());
			assertEquals(401, google(token(wrong, nonce, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			assertEquals(401, google(token(key, nonce, "subject-one", "person@gmail.com", "https://evil.example", CLIENT, null, 300, true, null)).statusCode());
			assertEquals(401, google(token(key, nonce, "subject-one", "person@gmail.com", "https://accounts.google.com", "other-client", null, 300, true, null)).statusCode());
			assertEquals(401, google(token(key, nonce, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, null, -120, true, null)).statusCode());
			assertEquals(401, google(token(key, nonce, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, null, -1, true, null)).statusCode());
			assertEquals(401, google(token(key, nonce, "", "person@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			assertEquals(401, google(token(key, nonce, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, "other-client", 300, true, null)).statusCode());
			String signed = token(key, nonce, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null);
			var created = google(signed);
			assertEquals(200, created.statusCode());
			assertEquals("no-store", created.headers().firstValue("Cache-Control").orElse(""));
			assertTrue(requests.get() > 0);
			assertEquals(401, google(signed).statusCode());
			String access = json.readTree(created.body()).path("accessToken").asText();
			String id = json.readTree(get("/api/me", access).body()).path("id").asText();
			var returning = google(token(key, nonce(), "subject-one", "changed@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null));
			assertEquals(200, returning.statusCode());
			String returnedId = json.readTree(get("/api/me", json.readTree(returning.body()).path("accessToken").asText()).body()).path("id").asText();
			assertEquals(id, returnedId);
			assertEquals("person@gmail.com", jdbc.queryForObject("SELECT email FROM reader_users WHERE id=?", String.class, UUID.fromString(id)));
			String expiredNonce = nonce();
			jdbc.update("UPDATE auth_challenges SET expires_at=? WHERE token_hash=?", Timestamp.from(Instant.now().minusSeconds(1)), EmailChallenges.digest(expiredNonce));
			assertEquals(401, google(token(key, expiredNonce, "subject-one", "person@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			var external = google(token(key, nonce(), "external-subject", "owner@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null));
			assertEquals(202, external.statusCode());
			assertEquals("", external.body());
			String emailProof = fake.await(1);
			assertEquals(202, google(token(key, nonce(), "external-subject", "owner@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			String siblingProof = fake.await(2);
			assertEquals(202, google(token(key, nonce(), "unrelated-subject", "unrelated@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			fake.await(3);
			assertEquals(400, post("/api/auth/email-verification/confirm", "{\"token\":\"" + emailProof + "\",\"password\":\"safe-password\"}").statusCode());
			var confirmed = confirm(emailProof);
			assertEquals(200, confirmed.statusCode());
			assertEquals("no-store", confirmed.headers().firstValue("Cache-Control").orElse(""));
			assertEquals(400, confirm(emailProof).statusCode());
			assertEquals(400, confirm(siblingProof).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE purpose=? AND (pending_subject=? OR pending_email=?)", Integer.class, "GOOGLE_EMAIL_CONFIRMATION", "external-subject", "owner@external.example"));
			assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE purpose=? AND pending_subject=? AND consumed_at IS NULL", Integer.class, "GOOGLE_EMAIL_CONFIRMATION", "unrelated-subject"));
			String externalAccess = json.readTree(confirmed.body()).path("accessToken").asText();
			assertNotEquals(id, json.readTree(get("/api/me", externalAccess).body()).path("id").asText());
			var note = authenticatedPost("/api/notes", "{\"content\":\"synthetic Google note\"}", access);
			assertEquals(201, note.statusCode());
			assertEquals(404, get(note.headers().firstValue("Location").orElseThrow(), externalAccess).statusCode());
			assertEquals(204, authenticatedDelete("/api/me", externalAccess).statusCode());
			assertEquals(400, confirm(siblingProof).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE purpose=? AND (pending_subject=? OR pending_email=?)", Integer.class, "GOOGLE_EMAIL_CONFIRMATION", "external-subject", "owner@external.example"));
			jdbc.update("INSERT INTO reader_users(id,email,password_hash,email_verified) VALUES(?,?,?,?)", UUID.randomUUID(), "existing@gmail.com", "synthetic-existing-hash", true);
			assertEquals(409, google(token(key, nonce(), "collision-subject", "existing@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM external_identities WHERE subject=?", Integer.class, "collision-subject"));
			assertEquals("synthetic-existing-hash", jdbc.queryForObject("SELECT password_hash FROM reader_users WHERE email=?", String.class, "existing@gmail.com"));
			assertEquals(202, google(token(key, nonce(), "pending-subject", "pending@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			String pending = fake.await(4);
			jdbc.update("INSERT INTO reader_users(id,email,email_verified) VALUES(?,?,?)", UUID.randomUUID(), "pending@external.example", true);
			assertEquals(409, confirm(pending).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM external_identities WHERE subject=?", Integer.class, "pending-subject"));
			var workspace = google(token(key, nonce(), "workspace-subject", "member@corp.example", "https://accounts.google.com", CLIENT, null, 300, true, "corp.example"));
			assertEquals(200, workspace.statusCode());
			assertEquals(200, google(token(key, nonce(), "issuer-subject", "issuer@gmail.com", "accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			assertFalse(workspace.body().contains("synthetic-client"));
			String multiNonce = nonce();
			String simultaneous = token(key, multiNonce, "concurrent-subject", "concurrent@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null);
			var one = CompletableFuture.supplyAsync(() -> uncheckedGoogle(simultaneous));
			var two = CompletableFuture.supplyAsync(() -> uncheckedGoogle(simultaneous));
			assertTrue((one.get() == 200 && two.get() == 401) || (one.get() == 401 && two.get() == 200));
			String expiredProofNonce = nonce();
			assertEquals(202, google(token(key, expiredProofNonce, "expired-subject", "expired@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			String expiredProof = fake.await(5);
			jdbc.update("UPDATE auth_challenges SET expires_at=? WHERE token_hash=?", Timestamp.from(Instant.now().minusSeconds(1)), EmailChallenges.digest(expiredProof));
			assertEquals(400, confirm(expiredProof).statusCode());
			assertEquals(202, google(token(key, nonce(), "parallel-subject", "parallel@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
			String parallelProof = fake.await(6);
			String parallelToken = token(key, nonce(), "parallel-subject", "parallel@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null);
			var newAttempt = CompletableFuture.supplyAsync(() -> uncheckedGoogle(parallelToken));
			var confirmation = CompletableFuture.supplyAsync(() -> uncheckedConfirm(parallelProof));
			assertEquals(200, confirmation.get().statusCode());
			int attemptStatus = newAttempt.get();
			assertTrue(attemptStatus == 200 || attemptStatus == 202);
			if (attemptStatus == 202) assertEquals(400, confirm(fake.await(7)).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE purpose=? AND (pending_subject=? OR pending_email=?)", Integer.class, "GOOGLE_EMAIL_CONFIRMATION", "parallel-subject", "parallel@external.example"));
			verifyRetiredPendingRace(jdbc, fake);
			verifyDeleteRace(jdbc);
			assertEquals(202, google(token(key, nonce(), "unverified-subject", "unverified@gmail.com", "https://accounts.google.com", CLIENT, null, 300, false, null)).statusCode());
			assertEquals(200, google(multipleAudience(nonce(), CLIENT)).statusCode());
			assertFalse(output.toString().contains(signed));
			assertFalse(output.toString().contains(emailProof));
			server.stop(0);
			var unavailable = new GoogleTokenVerifier(NimbusJwtDecoder.withJwkSetUri(jwksUrl).build(), CLIENT);
			assertThrows(GoogleTokenVerifier.Unavailable.class, () -> unavailable.verify(signed));
		} finally { server.stop(0); }
	}

	private String nonce() throws Exception {
		var response = post("/api/auth/google/challenge", null);
		assertEquals(200, response.statusCode());
		return json.readTree(response.body()).path("nonce").asText();
	}
	private HttpResponse<String> google(String token) throws Exception { return post("/api/auth/google", "{\"idToken\":\"" + token + "\"}"); }
	private int uncheckedGoogle(String token) {
		try { return google(token).statusCode(); } catch (Exception ex) { throw new IllegalStateException(ex); }
	}
	private HttpResponse<String> uncheckedGoogleResponse(String token) {
		try { return google(token); } catch (Exception ex) { throw new IllegalStateException(ex); }
	}
	private HttpResponse<String> uncheckedConfirm(String token) {
		try { return confirm(token); } catch (Exception ex) { throw new IllegalStateException(ex); }
	}
	private HttpResponse<String> uncheckedDelete(String token) {
		try { return authenticatedDelete("/api/me", token); } catch (Exception ex) { throw new IllegalStateException(ex); }
	}
	private void verifyDeleteRace(JdbcTemplate jdbc) throws Exception {
		var account = google(token(key, nonce(), "delete-race-subject", "delete-race@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null));
		assertEquals(200, account.statusCode());
		String access = json.readTree(account.body()).path("accessToken").asText();
		String next = token(key, nonce(), "delete-race-subject", "delete-race@gmail.com", "https://accounts.google.com", CLIENT, null, 300, true, null);
		try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
			connection.setAutoCommit(false);
			try (var lock = connection.prepareStatement("SELECT id FROM google_identity_lock WHERE id=1 FOR UPDATE")) { lock.executeQuery().close(); }
			var deleting = CompletableFuture.supplyAsync(() -> uncheckedDelete(access));
			var signingIn = CompletableFuture.supplyAsync(() -> uncheckedGoogleResponse(next));
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
			boolean waiting = false;
			while (System.nanoTime() < deadline) {
				Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL AND EXECUTING_STATEMENT LIKE '%google_identity_lock%FOR UPDATE%'", Integer.class);
				if (count != null && count >= 2) { waiting = true; break; }
				Thread.sleep(50);
			}
			assertTrue(waiting, "both operations must reach the identity lock");
			connection.commit();
			assertEquals(204, deleting.get(30, TimeUnit.SECONDS).statusCode());
			var result = signingIn.get(30, TimeUnit.SECONDS);
			int status = result.statusCode();
			assertTrue(status == 200 || status == 401);
			if (status == 200) assertEquals(401, get("/api/me", json.readTree(result.body()).path("accessToken").asText()).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE purpose=? AND (pending_subject=? OR pending_email=?)", Integer.class, "GOOGLE_EMAIL_CONFIRMATION", "delete-race-subject", "delete-race@gmail.com"));
		}
	}
	private void verifyRetiredPendingRace(JdbcTemplate jdbc, EmailAuthIntegrationTest.FakeDelivery fake) throws Exception {
		int delivery = fake.sent.size() + 1;
		assertEquals(202, google(token(key, nonce(), "retired-subject", "retired@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null)).statusCode());
		String proof = fake.await(delivery);
		String next = token(key, nonce(), "retired-subject", "retired@external.example", "https://accounts.google.com", CLIENT, null, 300, true, null);
		try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
			connection.setAutoCommit(false);
			try (var lock = connection.prepareStatement("SELECT id FROM google_identity_lock WHERE id=1 FOR UPDATE")) { lock.executeQuery().close(); }
			var signingIn = CompletableFuture.supplyAsync(() -> uncheckedGoogle(next));
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
			boolean waiting = false;
			while (System.nanoTime() < deadline) {
				Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL AND EXECUTING_STATEMENT LIKE '%google_identity_lock%FOR UPDATE%'", Integer.class);
				if (count != null && count > 0) { waiting = true; break; }
				Thread.sleep(50);
			}
			assertTrue(waiting, "new attempt must observe pending proof before retirement");
			try (var retire = connection.prepareStatement("UPDATE auth_challenges SET consumed_at=?,pending_subject=NULL,pending_email=NULL WHERE token_hash=?")) {
				retire.setTimestamp(1, Timestamp.from(Instant.now())); retire.setString(2, EmailChallenges.digest(proof)); retire.executeUpdate();
			}
			connection.commit();
			assertEquals(401, signingIn.get(30, TimeUnit.SECONDS));
			assertEquals(400, confirm(proof).statusCode());
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE purpose=? AND (pending_subject=? OR pending_email=?)", Integer.class, "GOOGLE_EMAIL_CONFIRMATION", "retired-subject", "retired@external.example"));
		}
	}
	private HttpResponse<String> confirm(String token) throws Exception { return post("/api/auth/google/email-confirmation", "{\"token\":\"" + token + "\"}"); }
	private HttpResponse<String> post(String path, String body) throws Exception {
		var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (body != null) req.header("Content-Type", "application/json");
		return http.send(req.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}
	private HttpResponse<String> get(String path, String access) throws Exception {
		return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Authorization", "Bearer " + access).GET().build(), HttpResponse.BodyHandlers.ofString());
	}
	private HttpResponse<String> authenticatedPost(String path, String body, String access) throws Exception {
		return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Authorization", "Bearer " + access)
				.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}
	private HttpResponse<String> authenticatedDelete(String path, String access) throws Exception {
		String id = json.readTree(get("/api/me", access).body()).path("id").asText();
		return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Authorization", "Bearer " + access).header("X-Confirm-Delete", id).DELETE().build(), HttpResponse.BodyHandlers.ofString());
	}
	private String token(RSAKey signer, String nonce, String subject, String email, String issuer, String audience, String azp, int seconds, boolean verified, String hd) throws Exception {
		var claims = new JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(subject).expirationTime(Date.from(Instant.now().plusSeconds(seconds)))
				.issueTime(new Date()).claim("nonce", nonce).claim("email", email).claim("email_verified", verified);
		if (azp != null) claims.claim("azp", azp);
		if (hd != null) claims.claim("hd", hd);
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("local-key").build(), claims.build());
		jwt.sign(new RSASSASigner(signer.toPrivateKey()));
		return jwt.serialize();
	}
	private String multipleAudience(String nonce, String azp) throws Exception {
		var claims = new JWTClaimsSet.Builder().issuer("https://accounts.google.com").audience(List.of(CLIENT, "other-client"))
				.subject("multi-subject").expirationTime(Date.from(Instant.now().plusSeconds(300))).issueTime(new Date())
				.claim("nonce", nonce).claim("email", "multi@gmail.com").claim("email_verified", true);
		if (azp != null) claims.claim("azp", azp);
		var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("local-key").build(), claims.build());
		jwt.sign(new RSASSASigner(key.toPrivateKey()));
		return jwt.serialize();
	}
}
