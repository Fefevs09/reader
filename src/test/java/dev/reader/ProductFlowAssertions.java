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
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ProductFlowAssertions {
	private ProductFlowAssertions() {}
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final JsonMapper JSON = JsonMapper.builder().build();

	static void verify(int port, JdbcTemplate jdbc) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
		UUID legacy = UUID.randomUUID();
		jdbc.update("INSERT INTO notes (id,owner,content) VALUES (?,?,?)", legacy, "legacy-owner", "legacy note");
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", alice, "alice-product@example.test", encoder.encode("alice-pass"), true);
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", bob, "bob-product@example.test", encoder.encode("bob-pass"), true);
		var anonymous = request(port, "GET", "/api/notes/00000000-0000-0000-0000-000000000000", null, null);
		assertEquals(401, anonymous.statusCode());
		assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElse(""));
		String basic = "Basic " + Base64.getEncoder().encodeToString("operator:operator-pass".getBytes(StandardCharsets.UTF_8));
		assertEquals(401, request(port, "GET", "/api/notes/00000000-0000-0000-0000-000000000000", null, basic).statusCode());
		assertEquals(401, request(port, "POST", "/api/auth/login", "{\"email\":\"alice-product@example.test\",\"password\":\"wrong\"}", null).statusCode());
		JsonNode first = login(port, "alice-product@example.test", "alice-pass");
		JsonNode second = login(port, "bob-product@example.test", "bob-pass");
		String access = first.path("accessToken").asText();
		assertEquals(200, request(port, "GET", "/api/me", null, "bEaReR " + access).statusCode());
		var profile = request(port, "GET", "/api/me", null, "Bearer " + access);
		assertEquals(alice.toString(), JSON.readTree(profile.body()).path("id").asText());
		assertTrue(JSON.readTree(profile.body()).path("noStressMode").asBoolean());
		assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT no_stress_mode FROM reader_users WHERE id=?", Boolean.class, alice));
		var updated = request(port, "PATCH", "/api/me", "{\"displayName\":\"Alice 🌱\"}", "Bearer " + access);
		assertEquals(200, updated.statusCode());
		assertEquals("Alice 🌱", JSON.readTree(updated.body()).path("displayName").asText());
		assertTrue(JSON.readTree(updated.body()).path("noStressMode").asBoolean());
		var disabled = request(port, "PATCH", "/api/me", "{\"noStressMode\":false}", "Bearer " + access);
		assertEquals(200, disabled.statusCode());
		assertFalse(JSON.readTree(disabled.body()).path("noStressMode").asBoolean());
		assertEquals("Alice 🌱", JSON.readTree(disabled.body()).path("displayName").asText());
		assertEquals(Boolean.FALSE, jdbc.queryForObject("SELECT no_stress_mode FROM reader_users WHERE id=?", Boolean.class, alice));
		var enabled = request(port, "PATCH", "/api/me", "{\"noStressMode\":true}", "Bearer " + access);
		assertEquals(200, enabled.statusCode());
		assertTrue(JSON.readTree(enabled.body()).path("noStressMode").asBoolean());
		var both = request(port, "PATCH", "/api/me", "{\"displayName\":\"Ada\",\"noStressMode\":true}", "Bearer " + access);
		assertEquals(200, both.statusCode());
		assertEquals("Ada", JSON.readTree(both.body()).path("displayName").asText());
		assertTrue(JSON.readTree(both.body()).path("noStressMode").asBoolean());
		var nameOnly = request(port, "PATCH", "/api/me", "{\"displayName\":\"Alice\"}", "Bearer " + access);
		assertEquals(200, nameOnly.statusCode());
		assertEquals("Alice", JSON.readTree(nameOnly.body()).path("displayName").asText());
		assertTrue(JSON.readTree(nameOnly.body()).path("noStressMode").asBoolean());
		for (String invalid : new String[] {"{}", "{\"noStressMode\":null}", "{\"noStressMode\":\"no\"}", "{\"unknown\":true}"}) {
			assertEquals(400, request(port, "PATCH", "/api/me", invalid, "Bearer " + access).statusCode(), invalid);
		}
		assertEquals("Alice", jdbc.queryForObject("SELECT display_name FROM reader_users WHERE id=?", String.class, alice));
		assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT no_stress_mode FROM reader_users WHERE id=?", Boolean.class, alice));
		JsonNode bobSessions = JSON.readTree(request(port, "GET", "/api/me/sessions", null, "Bearer " + second.path("accessToken").asText()).body());
		String bobSession = bobSessions.get(0).path("id").asText();
		assertEquals(404, request(port, "DELETE", "/api/me/sessions/" + bobSession, null, "Bearer " + access).statusCode());
		JsonNode extraSession = login(port, "alice-product@example.test", "alice-pass");
		JsonNode extraList = JSON.readTree(request(port, "GET", "/api/me/sessions", null, "Bearer " + extraSession.path("accessToken").asText()).body());
		String extraId = null;
		for (JsonNode item : extraList) if (item.path("current").asBoolean()) extraId = item.path("id").asText();
		assertTrue(extraId != null);
		assertEquals(204, request(port, "DELETE", "/api/me/sessions/" + extraId, null, "Bearer " + access).statusCode());
		assertEquals(401, request(port, "GET", "/api/me", null, "Bearer " + extraSession.path("accessToken").asText()).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE access_hash=? OR refresh_hash=?", Integer.class,
				first.path("accessToken").asText(), first.path("refreshToken").asText()));
		var bobNote = request(port, "POST", "/api/notes", "{\"content\":\"Bob private\"}", "Bearer " + second.path("accessToken").asText());
		assertEquals(201, bobNote.statusCode());
		var created = request(port, "POST", "/api/notes", "{\"content\":\"private 🌱\"}", "Bearer " + access);
		assertEquals(201, created.statusCode());
		String location = created.headers().firstValue("Location").orElseThrow();
		assertEquals(200, request(port, "GET", location, null, "Bearer " + access).statusCode());
		assertEquals(404, request(port, "GET", location, null, "Bearer " + second.path("accessToken").asText()).statusCode());
		String refresh = first.path("refreshToken").asText();
		var rotation = request(port, "POST", "/api/auth/refresh", "{\"refreshToken\":\"" + refresh + "\"}", null);
		assertEquals(200, rotation.statusCode());
		JsonNode rotated = JSON.readTree(rotation.body());
		assertNotEquals(access, rotated.path("accessToken").asText());
		assertEquals(401, request(port, "GET", location, null, "Bearer " + access).statusCode());
		assertEquals(401, request(port, "POST", "/api/auth/refresh", "{\"refreshToken\":\"" + refresh + "\"}", null).statusCode());
		assertEquals(401, request(port, "GET", location, null, "Bearer " + rotated.path("accessToken").asText()).statusCode());
		JsonNode concurrent = login(port, "alice-product@example.test", "alice-pass");
		String body = "{\"refreshToken\":\"" + concurrent.path("refreshToken").asText() + "\"}";
		var one = CompletableFuture.supplyAsync(() -> unchecked(port, body));
		var two = CompletableFuture.supplyAsync(() -> unchecked(port, body));
		var a = one.get(); var b = two.get();
		assertTrue((a.statusCode() == 200 && b.statusCode() == 401) || (a.statusCode() == 401 && b.statusCode() == 200));
		JsonNode winner = JSON.readTree(a.statusCode() == 200 ? a.body() : b.body());
		assertEquals(401, request(port, "GET", location, null, "Bearer " + winner.path("accessToken").asText()).statusCode());
		JsonNode logoutRace = login(port, "alice-product@example.test", "alice-pass");
		String raceBody = "{\"refreshToken\":\"" + logoutRace.path("refreshToken").asText() + "\"}";
		var refreshing = CompletableFuture.supplyAsync(() -> unchecked(port, raceBody));
		var loggingOut = CompletableFuture.supplyAsync(() -> uncheckedLogout(port, logoutRace.path("accessToken").asText()));
		var refreshResult = refreshing.get();
		var logoutResult = loggingOut.get();
		assertTrue(logoutResult.statusCode() == 204 || logoutResult.statusCode() == 401);
		if (logoutResult.statusCode() == 204 && refreshResult.statusCode() == 200) {
			String raceAccess = JSON.readTree(refreshResult.body()).path("accessToken").asText();
			assertEquals(401, request(port, "GET", "/api/me", null, "Bearer " + raceAccess).statusCode());
		}
		JsonNode oldAuth = login(port, "alice-product@example.test", "alice-pass");
		JsonNode ownSessions = JSON.readTree(request(port, "GET", "/api/me/sessions", null, "Bearer " + oldAuth.path("accessToken").asText()).body());
		String current = null;
		for (JsonNode item : ownSessions) if (item.path("current").asBoolean()) current = item.path("id").asText();
		assertTrue(current != null);
		jdbc.update("UPDATE auth_sessions SET authenticated_at=? WHERE id=?", java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1200)), UUID.fromString(current));
		var renewed = request(port, "POST", "/api/auth/refresh", "{\"refreshToken\":\"" + oldAuth.path("refreshToken").asText() + "\"}", null);
		assertEquals(200, renewed.statusCode());
		String renewedAccess = JSON.readTree(renewed.body()).path("accessToken").asText();
		assertEquals(401, request(port, "DELETE", "/api/me", null, "Bearer " + renewedAccess, alice.toString()).statusCode());
		JsonNode recent = login(port, "alice-product@example.test", "alice-pass");
		assertEquals(204, request(port, "DELETE", "/api/me", null, "Bearer " + recent.path("accessToken").asText(), alice.toString()).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, alice));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE owner_user_id=?", Integer.class, alice));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND owner=?", Integer.class, legacy, "legacy-owner"));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, bob));
		assertEquals(200, request(port, "GET", bobNote.headers().firstValue("Location").orElseThrow(), null, "Bearer " + second.path("accessToken").asText()).statusCode());
		assertEquals(204, request(port, "POST", "/api/auth/logout", null, "Bearer " + second.path("accessToken").asText()).statusCode());
		assertEquals(401, request(port, "GET", location, null, "Bearer " + second.path("accessToken").asText()).statusCode());
	}

	private static JsonNode login(int port, String email, String password) throws Exception {
		var response = request(port, "POST", "/api/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", null);
		assertEquals(200, response.statusCode());
		assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
		return JSON.readTree(response.body());
	}
	private static HttpResponse<String> unchecked(int port, String body) {
		try { return request(port, "POST", "/api/auth/refresh", body, null); }
		catch (Exception ex) { throw new IllegalStateException(ex); }
	}
	private static HttpResponse<String> uncheckedLogout(int port, String token) {
		try { return request(port, "POST", "/api/auth/logout", null, "Bearer " + token); }
		catch (Exception ex) { throw new IllegalStateException(ex); }
	}
	private static HttpResponse<String> request(int port, String method, String path, String body, String authorization) throws Exception {
		return request(port, method, path, body, authorization, null);
	}

	private static HttpResponse<String> request(int port, String method, String path, String body, String authorization, String confirm) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (authorization != null) builder.header("Authorization", authorization);
		if (confirm != null) builder.header("X-Confirm-Delete", confirm);
		if (body != null) builder.header("Content-Type", "application/json");
		return HTTP.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}
}
