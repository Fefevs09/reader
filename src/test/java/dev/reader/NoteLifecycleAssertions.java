package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Instant;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class NoteLifecycleAssertions {
	private NoteLifecycleAssertions() {}
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final String TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?Z";

	static void verify(int port, JdbcTemplate jdbc) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID alice = UUID.randomUUID();
		UUID bob = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", alice, "note-lifecycle-a@example.test", encoder.encode("lifecycle-a-pass"), true);
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", bob, "note-lifecycle-b@example.test", encoder.encode("lifecycle-b-pass"), true);
		String aliceToken = login(port, "note-lifecycle-a@example.test", "lifecycle-a-pass");
		String bobToken = login(port, "note-lifecycle-b@example.test", "lifecycle-b-pass");

		var created = request(port, "POST", "/api/notes", "{\"content\":\"original\"}", bearer(aliceToken), "application/json", null);
		assertEquals(201, created.statusCode());
		JsonNode note = JSON.readTree(created.body());
		assertEquals("original", note.path("content").asText());
		assertEquals(1, note.path("version").asInt());
		assertEquals(note.path("createdAt").asText(), note.path("updatedAt").asText());
		assertTrue(note.path("createdAt").asText().matches(TIMESTAMP), note.path("createdAt").asText());
		String location = created.headers().firstValue("Location").orElseThrow();
		UUID noteId = UUID.fromString(note.path("id").asText());
		assertEquals("/api/notes/" + noteId, location);
		var fetched = request(port, "GET", location, null, bearer(aliceToken), null, null);
		assertEquals(200, fetched.statusCode());
		assertEquals(created.body(), fetched.body());

		var identical = request(port, "PUT", location, "{\"content\":\"original\"}", bearer(aliceToken), "application/json", null);
		assertEquals(200, identical.statusCode());
		assertEquals(created.body(), identical.body());
		assertEquals(0, countVersions(jdbc, noteId));

		var edited = request(port, "PUT", location, "{\"content\":\"revised\"}", bearer(aliceToken), "application/json", null);
		assertEquals(200, edited.statusCode());
		JsonNode revision = JSON.readTree(edited.body());
		assertEquals("revised", revision.path("content").asText());
		assertEquals(2, revision.path("version").asInt());
		assertEquals(note.path("createdAt").asText(), revision.path("createdAt").asText());
		assertEquals(edited.body(), request(port, "GET", location, null, bearer(aliceToken), null, null).body());
		assertEquals(List.of(1), versions(jdbc, noteId));
		assertEquals("original", jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=1", String.class, noteId));

		var invalid = request(port, "PUT", location, "{\"content\":42}", bearer(aliceToken), "application/json", null);
		assertProblem(invalid, 400);
		var duplicate = request(port, "PUT", location, "{\"content\":\"a\",\"content\":\"b\"}", bearer(aliceToken), "application/json", null);
		assertProblem(duplicate, 400);
		var badId = request(port, "PUT", "/api/notes/not-a-uuid", "{\"content\":\"x\"}", bearer(aliceToken), "application/json", null);
		assertProblem(badId, 400);
		var unsupported = request(port, "PUT", location, "content=x", bearer(aliceToken), "application/x-www-form-urlencoded", null);
		assertProblem(unsupported, 415);
		assertTrue(unsupported.headers().firstValue("Accept").orElse("").contains("application/json"));
		var anonymous = request(port, "PUT", location, "{\"content\":\"x\"}", null, "application/json", null);
		assertProblem(anonymous, 401);
		assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElse(""));
		var foreign = request(port, "PUT", location, "{\"content\":\"stolen\"}", bearer(bobToken), "application/json", null);
		assertProblem(foreign, 404);
		assertFalse(foreign.body().contains("revised"));
		assertEquals("revised", jdbc.queryForObject("SELECT content FROM notes WHERE id=?", String.class, noteId));
		assertEquals(2, jdbc.queryForObject("SELECT version FROM notes WHERE id=?", Integer.class, noteId));

		var bobNote = request(port, "POST", "/api/notes", "{\"content\":\"bob-stays\"}", bearer(bobToken), "application/json", null);
		assertEquals(201, bobNote.statusCode(), bobNote.body());
		String bobLocation = bobNote.headers().firstValue("Location").orElseThrow();

		var rotated = request(port, "POST", "/api/notes", "{\"content\":\"base\"}", bearer(aliceToken), "application/json", null);
		assertEquals(201, rotated.statusCode());
		String rotatedLocation = rotated.headers().firstValue("Location").orElseThrow();
		UUID rotatedId = UUID.fromString(JSON.readTree(rotated.body()).path("id").asText());
		for (int edit = 1; edit <= 4; edit++) {
			var response = request(port, "PUT", rotatedLocation, "{\"content\":\"edit-" + edit + "\"}", bearer(aliceToken), "application/json", null);
			assertEquals(200, response.statusCode(), response.body());
		}
		assertEquals(List.of(3, 4), versions(jdbc, rotatedId));
		assertEquals("edit-2", jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=3", String.class, rotatedId));
		assertEquals("edit-3", jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=4", String.class, rotatedId));
		JsonNode current = JSON.readTree(request(port, "GET", rotatedLocation, null, bearer(aliceToken), null, null).body());
		assertEquals(5, current.path("version").asInt());
		assertEquals("edit-4", current.path("content").asText());
		assertVersionHistory(port, jdbc, rotatedLocation, rotatedId, current, aliceToken, bobToken);

		var firstWrite = request(port, "PUT", location, "{\"content\":\"first-write\"}", bearer(aliceToken), "application/json", "\"stale\"");
		assertEquals(200, firstWrite.statusCode(), firstWrite.body());
		var lastWrite = request(port, "PUT", location, "{\"content\":\"last-write\"}", bearer(aliceToken), "application/json", "\"stale\"");
		assertEquals(200, lastWrite.statusCode(), lastWrite.body());
		assertEquals("last-write", JSON.readTree(lastWrite.body()).path("content").asText());
		assertEquals(JSON.readTree(firstWrite.body()).path("version").asInt() + 1, JSON.readTree(lastWrite.body()).path("version").asInt());
		assertEquals("last-write", jdbc.queryForObject("SELECT content FROM notes WHERE id=?", String.class, noteId));

		assertTrue(countVersions(jdbc, noteId) > 0);
		assertTrue(countVersions(jdbc, rotatedId) > 0);
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(aliceToken), null, null).statusCode());
		assertEquals(0, countVersions(jdbc, noteId));
		assertEquals(0, countVersions(jdbc, rotatedId));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? OR owner_user_id=?", Integer.class, noteId, alice));
		assertEquals(200, request(port, "GET", bobLocation, null, bearer(bobToken), null, null).statusCode());
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE owner_user_id=?", Integer.class, bob));
	}

	private static void assertVersionHistory(int port, JdbcTemplate jdbc, String location, UUID noteId, JsonNode current, String ownerToken, String otherToken) throws Exception {
		String versions = location + "/versions";
		var listed = request(port, "GET", versions, null, bearer(ownerToken), null, null);
		assertEquals(200, listed.statusCode(), listed.body());
		JsonNode page = JSON.readTree(listed.body());
		assertEquals(0, page.path("page").asInt());
		assertEquals(30, page.path("size").asInt());
		assertFalse(page.path("hasNext").asBoolean());
		assertEquals(2, page.path("items").size());
		assertEquals(4, page.path("items").get(0).path("version").asInt());
		assertEquals(3, page.path("items").get(1).path("version").asInt());
		assertTrue(page.path("items").get(0).path("createdAt").asText().matches(TIMESTAMP), page.toString());
		assertFalse(page.path("items").get(0).has("content"));
		var firstPage = JSON.readTree(request(port, "GET", versions + "?page=0&size=1", null, bearer(ownerToken), null, null).body());
		assertEquals(4, firstPage.path("items").get(0).path("version").asInt());
		assertTrue(firstPage.path("hasNext").asBoolean());
		assertEquals(1, firstPage.path("size").asInt());
		var secondPage = JSON.readTree(request(port, "GET", versions + "?page=1&size=1", null, bearer(ownerToken), null, null).body());
		assertEquals(3, secondPage.path("items").get(0).path("version").asInt());
		assertFalse(secondPage.path("hasNext").asBoolean());
		assertProblem(request(port, "GET", versions + "?page=-1", null, bearer(ownerToken), null, null), 400);

		JsonNode archived = JSON.readTree(request(port, "GET", versions + "/4", null, bearer(ownerToken), null, null).body());
		assertEquals(noteId.toString(), archived.path("noteId").asText());
		assertEquals(4, archived.path("version").asInt());
		assertEquals("edit-3", archived.path("content").asText());
		assertTrue(archived.path("createdAt").asText().matches(TIMESTAMP), archived.toString());
		JsonNode live = JSON.readTree(request(port, "GET", versions + "/5", null, bearer(ownerToken), null, null).body());
		assertEquals("edit-4", live.path("content").asText());
		assertEquals(5, live.path("version").asInt());
		assertEquals(current.path("updatedAt").asText(), live.path("createdAt").asText());
		assertProblem(request(port, "GET", versions + "/1", null, bearer(ownerToken), null, null), 404);
		assertProblem(request(port, "GET", versions + "/99", null, bearer(ownerToken), null, null), 404);
		for (String invalid : new String[] {"0", "-1", "1.5", "abc"}) {
			assertProblem(request(port, "GET", versions + "/" + invalid, null, bearer(ownerToken), null, null), 400);
			assertProblem(request(port, "POST", versions + "/" + invalid + "/restore", null, bearer(ownerToken), null, null), 400);
		}
		assertProblem(request(port, "GET", versions, null, null, null, null), 401);
		assertProblem(request(port, "GET", versions + "/4", null, null, null, null), 401);
		assertProblem(request(port, "POST", versions + "/4/restore", null, null, null, null), 401);
		assertProblem(request(port, "GET", versions, null, bearer(otherToken), null, null), 404);
		assertProblem(request(port, "GET", versions + "/4", null, bearer(otherToken), null, null), 404);
		assertProblem(request(port, "POST", versions + "/4/restore", null, bearer(otherToken), null, null), 404);
		assertEquals(List.of(3, 4), versions(jdbc, noteId));

		var missing = request(port, "POST", versions + "/2/restore", null, bearer(ownerToken), null, null);
		assertProblem(missing, 404);
		assertEquals(5, jdbc.queryForObject("SELECT version FROM notes WHERE id=?", Integer.class, noteId));
		var unchanged = request(port, "POST", versions + "/5/restore", null, bearer(ownerToken), null, null);
		assertEquals(200, unchanged.statusCode(), unchanged.body());
		assertEquals(5, JSON.readTree(unchanged.body()).path("version").asInt());
		assertEquals("edit-4", JSON.readTree(unchanged.body()).path("content").asText());
		assertEquals(List.of(3, 4), versions(jdbc, noteId));

		String preservedContent = jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=4", String.class, noteId);
		Instant preservedAt = jdbc.queryForObject("SELECT created_at FROM note_versions WHERE note_id=? AND version=4", java.sql.Timestamp.class, noteId).toInstant();
		var restored = request(port, "POST", versions + "/4/restore", null, bearer(ownerToken), null, null);
		assertEquals(200, restored.statusCode(), restored.body());
		JsonNode after = JSON.readTree(restored.body());
		assertEquals(6, after.path("version").asInt());
		assertEquals("edit-3", after.path("content").asText());
		assertEquals(current.path("createdAt").asText(), after.path("createdAt").asText());
		assertEquals(preservedContent, jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=4", String.class, noteId));
		assertEquals(preservedAt, jdbc.queryForObject("SELECT created_at FROM note_versions WHERE note_id=? AND version=4", java.sql.Timestamp.class, noteId).toInstant());
		assertEquals("edit-4", jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=5", String.class, noteId));
		assertEquals(List.of(4, 5), versions(jdbc, noteId));
		assertEquals(after.toString(), JSON.readTree(request(port, "GET", location, null, bearer(ownerToken), null, null).body()).toString());

		var repeated = request(port, "POST", "/api/notes", "{\"content\":\"same-text\"}", bearer(ownerToken), "application/json", null);
		assertEquals(201, repeated.statusCode(), repeated.body());
		String repeatedLocation = repeated.headers().firstValue("Location").orElseThrow();
		assertEquals(200, request(port, "PUT", repeatedLocation, "{\"content\":\"other\"}", bearer(ownerToken), "application/json", null).statusCode());
		assertEquals(200, request(port, "PUT", repeatedLocation, "{\"content\":\"same-text\"}", bearer(ownerToken), "application/json", null).statusCode());
		var again = request(port, "POST", repeatedLocation + "/versions/1/restore", null, bearer(ownerToken), null, null);
		assertEquals(200, again.statusCode(), again.body());
		JsonNode copied = JSON.readTree(again.body());
		assertEquals(4, copied.path("version").asInt());
		assertEquals("same-text", copied.path("content").asText());
		assertEquals("other", jdbc.queryForObject("SELECT content FROM note_versions WHERE note_id=? AND version=2", String.class, UUID.fromString(copied.path("id").asText())));
	}

	static void verifyLegacy(int port, JdbcTemplate jdbc, String username, String password) throws Exception {
		String basic = "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
		var created = request(port, "POST", "/api/notes", "{\"content\":\"legacy text\"}", basic, "application/json", null);
		assertEquals(201, created.statusCode(), created.body());
		JsonNode note = JSON.readTree(created.body());
		assertEquals("legacy text", note.path("content").asText());
		assertEquals(1, note.path("version").asInt());
		assertEquals(note.path("createdAt").asText(), note.path("updatedAt").asText());
		assertTrue(note.path("createdAt").asText().matches(TIMESTAMP), note.path("createdAt").asText());
		String location = created.headers().firstValue("Location").orElseThrow();
		assertEquals(created.body(), request(port, "GET", location, null, basic, null, null).body());
		UUID id = UUID.fromString(note.path("id").asText());
		var edit = request(port, "PUT", location, "{\"content\":\"changed\"}", basic, "application/json", null);
		assertEquals(403, edit.statusCode());
		assertProblem(edit, 403);
		var versions = request(port, "GET", location + "/versions", null, basic, null, null);
		assertProblem(versions, 404);
		var oneVersion = request(port, "GET", location + "/versions/1", null, basic, null, null);
		assertProblem(oneVersion, 404);
		var restore = request(port, "POST", location + "/versions/1/restore", null, basic, null, null);
		assertProblem(restore, 403);
		assertEquals("legacy text", jdbc.queryForObject("SELECT content FROM notes WHERE id=? AND owner=?", String.class, id, username));
		assertEquals(1, jdbc.queryForObject("SELECT version FROM notes WHERE id=?", Integer.class, id));
		assertEquals(0, countVersions(jdbc, id));
	}

	private static String login(int port, String email, String password) throws Exception {
		var response = request(port, "POST", "/api/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", null, "application/json", null);
		assertEquals(200, response.statusCode(), response.body());
		return JSON.readTree(response.body()).path("accessToken").asText();
	}

	private static String bearer(String token) { return "Bearer " + token; }

	private static List<Integer> versions(JdbcTemplate jdbc, UUID noteId) {
		return jdbc.query("SELECT version FROM note_versions WHERE note_id=? ORDER BY version", (rs, row) -> rs.getInt(1), noteId);
	}

	private static int countVersions(JdbcTemplate jdbc, UUID noteId) {
		Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM note_versions WHERE note_id=?", Integer.class, noteId);
		if (count == null) throw new AssertionError("Version count query returned no result");
		return count;
	}

	private static HttpResponse<String> request(int port, String method, String path, String body, String authorization, String contentType, String ifMatch) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (authorization != null) builder.header("Authorization", authorization);
		if (contentType != null) builder.header("Content-Type", contentType);
		if (ifMatch != null) builder.header("If-Match", ifMatch);
		return HTTP.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}

	private static void assertProblem(HttpResponse<String> response, int expectedStatus) {
		assertEquals(expectedStatus, response.statusCode(), response.body());
		assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"), response.body());
		assertTrue(response.body().contains("\"type\":\"about:blank\""), response.body());
		assertTrue(response.body().contains("\"status\":" + expectedStatus), response.body());
	}
}
