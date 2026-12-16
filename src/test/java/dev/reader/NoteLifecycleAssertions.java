package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class NoteLifecycleAssertions {
	private NoteLifecycleAssertions() {}
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final String TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?Z";

	static void verify(int port, JdbcTemplate jdbc, TrashPurge purge, FlippingAccountLockBoundary locks) throws Exception {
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
		assertNoteTrash(port, jdbc, alice, bob, aliceToken, bobToken);
		assertEmptyTrash(port, jdbc, purge, locks);
		assertAccountDeletion(port, jdbc, locks);
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(aliceToken), null, null, alice.toString()).statusCode());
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

	private static void assertNoteTrash(int port, JdbcTemplate jdbc, UUID alice, UUID bob, String aliceToken, String bobToken) throws Exception {
		var created = request(port, "POST", "/api/notes", "{\"content\":\"trash-me\"}", bearer(aliceToken), "application/json", null);
		assertEquals(201, created.statusCode(), created.body());
		String location = created.headers().firstValue("Location").orElseThrow();
		UUID noteId = UUID.fromString(JSON.readTree(created.body()).path("id").asText());
		assertEquals(200, request(port, "PUT", location, "{\"content\":\"trash-edited\"}", bearer(aliceToken), "application/json", null).statusCode());
		long before = jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, alice);
		assertEquals(204, request(port, "DELETE", location, null, bearer(aliceToken), null, null).statusCode());
		assertProblem(request(port, "GET", location, null, bearer(aliceToken), null, null), 404);
		assertProblem(request(port, "PUT", location, "{\"content\":\"nope\"}", bearer(aliceToken), "application/json", null), 404);
		assertProblem(request(port, "GET", location + "/versions", null, bearer(aliceToken), null, null), 404);
		assertProblem(request(port, "GET", location + "/versions/1", null, bearer(aliceToken), null, null), 404);
		assertProblem(request(port, "DELETE", location, null, bearer(aliceToken), null, null), 404);
		assertEquals(before + 1, jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, alice));
		assertEquals(before + 1, jdbc.queryForObject("SELECT trash_seq FROM notes WHERE id=?", Long.class, noteId));
		var listed = JSON.readTree(request(port, "GET", "/api/trash", null, bearer(aliceToken), null, null).body());
		assertEquals(1, listed.path("items").size());
		JsonNode item = listed.path("items").get(0);
		assertEquals("NOTE", item.path("type").asText());
		assertEquals(noteId.toString(), item.path("id").asText());
		assertEquals("trash-edited", item.path("content").asText());
		assertTrue(item.path("name").isNull());
		java.time.Instant deletedAt = java.time.Instant.parse(item.path("deletedAt").asText());
		assertEquals(deletedAt.plus(30, java.time.temporal.ChronoUnit.DAYS), java.time.Instant.parse(item.path("purgeAt").asText()));
		var restored = request(port, "POST", "/api/trash/notes/" + noteId + "/restore", null, bearer(aliceToken), null, null);
		assertEquals(200, restored.statusCode(), restored.body());
		assertEquals("trash-edited", JSON.readTree(restored.body()).path("content").asText());
		assertEquals(2, JSON.readTree(restored.body()).path("version").asInt());
		assertEquals(1, countVersions(jdbc, noteId));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND (deleted_at IS NOT NULL OR trash_seq IS NOT NULL)", Integer.class, noteId));
		assertEquals(200, request(port, "GET", location, null, bearer(aliceToken), null, null).statusCode());

		UUID ready = UUID.randomUUID();
		UUID finishing = UUID.randomUUID();
		UUID child = UUID.randomUUID();
		java.time.Instant lease = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusSeconds(120);
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				ready, alice, "IMAGE", "image/png", 10L, "a".repeat(64), noteId, "READY", "reader/files/final/" + ready, java.sql.Timestamp.from(lease), java.sql.Timestamp.from(lease));
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				finishing, alice, "IMAGE", "image/png", 20L, "b".repeat(64), noteId, "FINALIZING", "reader/files/final/" + finishing, java.sql.Timestamp.from(lease), java.sql.Timestamp.from(lease));
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,source_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				child, alice, "IMAGE", "image/png", 5L, "c".repeat(64), ready, "READY", "reader/files/final/" + child, java.sql.Timestamp.from(lease), java.sql.Timestamp.from(lease));
		assertEquals(204, request(port, "DELETE", location, null, bearer(aliceToken), null, null).statusCode());
		assertEquals(noteId, jdbc.queryForObject("SELECT note_id FROM reader_files WHERE id=?", UUID.class, ready));
		assertEquals(200, request(port, "POST", "/api/trash/notes/" + noteId + "/restore", null, bearer(aliceToken), null, null).statusCode());
		assertEquals(noteId, jdbc.queryForObject("SELECT note_id FROM reader_files WHERE id=?", UUID.class, ready));
		assertEquals(204, request(port, "DELETE", location, null, bearer(aliceToken), null, null).statusCode());
		long deletions = jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions", Long.class);
		long quota = jdbc.queryForObject("SELECT COALESCE(SUM(byte_size),0) FROM reader_files WHERE owner_id=?", Long.class, alice);
		assertTrue(TrashStore.deleteNote(jdbc, alice, noteId));
		assertFalse(TrashStore.deleteNote(jdbc, alice, noteId));
		assertEquals(deletions + 2, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions", Long.class));
		assertEquals(5L, jdbc.queryForObject("SELECT COALESCE(SUM(byte_size),0) FROM reader_files WHERE owner_id=?", Long.class, alice));
		assertEquals(quota - 30L, jdbc.queryForObject("SELECT COALESCE(SUM(byte_size),0) FROM reader_files WHERE owner_id=?", Long.class, alice));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id IN (?,?) OR note_id=?", Integer.class, ready, finishing, noteId));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id IN (?,?) AND note_id IS NULL", Integer.class, ready, finishing));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, noteId));
		assertEquals(child, jdbc.queryForObject("SELECT id FROM reader_files WHERE id=? AND source_id IS NULL AND byte_size=5", UUID.class, child));
		assertEquals(lease.plusSeconds(300), jdbc.queryForObject("SELECT delete_after FROM file_deletions WHERE object_key=?", java.sql.Timestamp.class, "reader/files/final/" + finishing).toInstant());
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, "reader/files/final/" + ready));

		UUID confirm = UUID.fromString(JSON.readTree(request(port, "POST", "/api/notes", "{\"content\":\"confirm\"}", bearer(aliceToken), "application/json", null).body()).path("id").asText());
		assertEquals(204, request(port, "DELETE", "/api/notes/" + confirm, null, bearer(aliceToken), null, null).statusCode());
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + confirm, null, bearer(aliceToken), null, null), 428);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, confirm));
		var mismatch = request(port, "DELETE", "/api/trash/notes/" + confirm, null, bearer(aliceToken), null, null, UUID.randomUUID().toString());
		assertProblem(mismatch, 412);
		assertEquals(204, request(port, "DELETE", "/api/trash/notes/" + confirm, null, bearer(aliceToken), null, null, confirm.toString().toUpperCase(java.util.Locale.ROOT)).statusCode());
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + confirm, null, bearer(aliceToken), null, null, confirm.toString()), 404);
		UUID absent = UUID.randomUUID();
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + absent, null, bearer(aliceToken), null, null), 428);
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + absent, null, bearer(aliceToken), null, null, absent.toString()), 404);
		var bobCreated = request(port, "POST", "/api/notes", "{\"content\":\"bob-trash\"}", bearer(bobToken), "application/json", null);
		UUID bobNote = UUID.fromString(JSON.readTree(bobCreated.body()).path("id").asText());
		assertEquals(204, request(port, "DELETE", "/api/notes/" + bobNote, null, bearer(bobToken), null, null).statusCode());
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + bobNote, null, bearer(aliceToken), null, null), 428);
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + bobNote, null, bearer(aliceToken), null, null, bobNote.toString()), 404);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, bobNote));
		assertEquals(204, request(port, "DELETE", "/api/trash/notes/" + bobNote, null, bearer(bobToken), null, null, bobNote.toString()).statusCode());

		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":false}", bearer(aliceToken), "application/json", null).statusCode());
		UUID open = UUID.fromString(JSON.readTree(request(port, "POST", "/api/notes", "{\"content\":\"open\"}", bearer(aliceToken), "application/json", null).body()).path("id").asText());
		assertEquals(204, request(port, "DELETE", "/api/notes/" + open, null, bearer(aliceToken), null, null).statusCode());
		assertEquals(204, request(port, "DELETE", "/api/trash/notes/" + open, null, bearer(aliceToken), null, null).statusCode());
		UUID kept = UUID.fromString(JSON.readTree(request(port, "POST", "/api/notes", "{\"content\":\"kept\"}", bearer(aliceToken), "application/json", null).body()).path("id").asText());
		assertEquals(204, request(port, "DELETE", "/api/notes/" + kept, null, bearer(aliceToken), null, null).statusCode());
		assertProblem(request(port, "DELETE", "/api/trash/notes/" + kept, null, bearer(aliceToken), null, null, UUID.randomUUID().toString()), 412);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, kept));
		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":true}", bearer(aliceToken), "application/json", null).statusCode());
	}

	private static void assertEmptyTrash(int port, JdbcTemplate jdbc, TrashPurge purge, FlippingAccountLockBoundary locks) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID user = UUID.randomUUID();
		UUID other = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", user, "empty-trash@example.test", encoder.encode("empty-pass"), true);
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", other, "empty-other@example.test", encoder.encode("empty-pass"), true);
		String token = login(port, "empty-trash@example.test", "empty-pass");
		String foreign = login(port, "empty-other@example.test", "empty-pass");
		var issued = request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null);
		assertEquals(200, issued.statusCode(), issued.body());
		assertTrue(issued.headers().firstValue("Cache-Control").orElse("").contains("no-store"), issued.headers().toString());
		JsonNode emptyToken = JSON.readTree(issued.body());
		assertEquals(300, emptyToken.path("expiresIn").asInt());
		assertEquals(0, emptyToken.path("itemCount").asInt());
		assertTrue(emptyToken.path("token").asText().matches("[A-Za-z0-9_-]{43}"), emptyToken.path("token").asText());
		String stored = jdbc.queryForObject("SELECT token_hash FROM trash_empty_tokens WHERE owner_user_id=? AND item_count=0", String.class, user).trim();
		assertEquals(digest(emptyToken.path("token").asText()), stored);
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trash_empty_tokens WHERE token_hash=?", Integer.class, emptyToken.path("token").asText()));

		UUID noteA = note(port, token, "A");
		UUID noteB = note(port, token, "B");
		UUID retired = note(port, token, "retired");
		UUID ready = UUID.randomUUID();
		UUID child = UUID.randomUUID();
		Instant lease = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(120);
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				ready, user, "IMAGE", "image/png", 10L, "d".repeat(64), retired, "READY", "reader/files/final/" + ready, Timestamp.from(lease), Timestamp.from(lease));
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,source_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				child, user, "IMAGE", "image/png", 4L, "e".repeat(64), ready, "READY", "reader/files/final/" + child, Timestamp.from(lease), Timestamp.from(lease));
		String folder = folder(port, token, "Folder F");
		trash(port, token, noteA);
		trash(port, token, noteB);
		trash(port, token, retired);
		assertEquals(204, request(port, "DELETE", "/api/folders/" + folder, null, bearer(token), null, null).statusCode());
		var snapshot = request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null);
		assertEquals(200, snapshot.statusCode(), snapshot.body());
		assertEquals(4, JSON.readTree(snapshot.body()).path("itemCount").asInt());
		String snapshotToken = JSON.readTree(snapshot.body()).path("token").asText();
		UUID noteC = note(port, token, "C");
		trash(port, token, noteC);
		assertEquals(200, request(port, "POST", "/api/trash/notes/" + noteB + "/restore", null, bearer(token), null, null).statusCode());
		assertEquals(200, request(port, "POST", "/api/trash/notes/" + noteA + "/restore", null, bearer(token), null, null).statusCode());
		trash(port, token, noteA);
		assertProblem(request(port, "DELETE", "/api/trash", null, bearer(token), null, null), 428);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=?", Integer.class, UUID.fromString(folder)));
		var mismatch = request(port, "DELETE", "/api/trash", null, bearer(token), null, null, UUID.randomUUID().toString());
		assertProblem(mismatch, 412);
		String altered = snapshotToken.substring(0, snapshotToken.length() - 1) + (snapshotToken.endsWith("a") ? "b" : "a");
		var otherToken = request(port, "POST", "/api/trash/empty-token", null, bearer(foreign), null, null);
		assertEquals(200, otherToken.statusCode(), otherToken.body());
		var expiredIssue = request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null);
		assertEquals(200, expiredIssue.statusCode(), expiredIssue.body());
		String expired = JSON.readTree(expiredIssue.body()).path("token").asText();
		jdbc.update("UPDATE trash_empty_tokens SET expires_at=? WHERE token_hash=?", Timestamp.from(Instant.now().minusSeconds(5)), digest(expired));
		for (String bad : List.of("trash", altered, JSON.readTree(otherToken.body()).path("token").asText(), expired)) {
			var rejected = request(port, "DELETE", "/api/trash", null, bearer(token), null, null, bad);
			assertProblem(rejected, 412);
			assertEquals(mismatch.body(), rejected.body());
		}
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, noteC));
		assertEquals(204, request(port, "DELETE", "/api/trash", null, bearer(token), null, null, snapshotToken).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=?", Integer.class, UUID.fromString(folder)));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, retired));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id=? OR note_id=?", Integer.class, ready, retired));
		assertEquals(child, jdbc.queryForObject("SELECT id FROM reader_files WHERE id=? AND source_id IS NULL", UUID.class, child));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, "reader/files/final/" + ready));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NULL", Integer.class, noteB));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, noteA));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, noteC));
		assertEquals(204, request(port, "DELETE", "/api/trash", null, bearer(token), null, null, snapshotToken).statusCode());
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, noteA));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, noteC));

		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":false}", bearer(token), "application/json", null).statusCode());
		var offToken = request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null);
		assertEquals(200, offToken.statusCode(), offToken.body());
		assertEquals(300, JSON.readTree(offToken.body()).path("expiresIn").asInt());
		assertEquals(204, request(port, "DELETE", "/api/trash", null, bearer(token), null, null).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE owner_user_id=? AND deleted_at IS NOT NULL", Integer.class, user));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NULL", Integer.class, noteB));
		UUID kept = note(port, token, "kept-off");
		UUID later = note(port, token, "later-off");
		trash(port, token, kept);
		String offSnapshot = JSON.readTree(request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null).body()).path("token").asText();
		trash(port, token, later);
		assertProblem(request(port, "DELETE", "/api/trash", null, bearer(token), null, null, "trash"), 412);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, later));
		assertEquals(204, request(port, "DELETE", "/api/trash", null, bearer(token), null, null, offSnapshot).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, kept));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, later));

		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":true}", bearer(token), "application/json", null).statusCode());
		UUID locked = note(port, token, "locked");
		trash(port, token, locked);
		locks.arm(user);
		try {
			assertEquals(204, request(port, "DELETE", "/api/trash", null, bearer(token), null, null).statusCode());
		} finally {
			locks.clear();
		}
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, locked));

		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":true}", bearer(token), "application/json", null).statusCode());
		UUID expiredNote = note(port, token, "expired-note");
		UUID freshNote = note(port, token, "fresh-note");
		UUID purgeFile = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				purgeFile, user, "IMAGE", "image/png", 7L, "f".repeat(64), expiredNote, "READY", "reader/files/final/" + purgeFile, Timestamp.from(lease), Timestamp.from(lease));
		trash(port, token, expiredNote);
		trash(port, token, freshNote);
		String purgeFolder = folder(port, token, "Purge folder");
		assertEquals(204, request(port, "DELETE", "/api/folders/" + purgeFolder, null, bearer(token), null, null).statusCode());
		var stale = JSON.readTree(request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null).body()).path("token").asText();
		var freshToken = JSON.readTree(request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null).body()).path("token").asText();
		jdbc.update("UPDATE trash_empty_tokens SET expires_at=? WHERE token_hash=?", Timestamp.from(Instant.now().minusSeconds(5)), digest(stale));
		jdbc.update("UPDATE notes SET deleted_at=? WHERE id=?", Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS)), expiredNote);
		jdbc.update("UPDATE folders SET deleted_at=? WHERE id=?", Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS)), UUID.fromString(purgeFolder));
		long deletions = jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions", Long.class);
		purge.purge();
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, expiredNote));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id=?", Integer.class, purgeFile));
		assertEquals(deletions + 1, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions", Long.class));
		assertEquals(0L, jdbc.queryForObject("SELECT COALESCE(SUM(byte_size),0) FROM reader_files WHERE id=?", Long.class, purgeFile));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, freshNote));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=?", Integer.class, UUID.fromString(purgeFolder)));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trash_empty_tokens WHERE token_hash=?", Integer.class, digest(stale)));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM trash_empty_tokens WHERE token_hash=?", Integer.class, digest(freshToken)));
		purge.purge();
		assertEquals(deletions + 1, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions", Long.class));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, freshNote));
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(token), null, null, user.toString()).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM trash_empty_tokens WHERE owner_user_id=?", Integer.class, user));
	}

	private static void assertAccountDeletion(int port, JdbcTemplate jdbc, FlippingAccountLockBoundary locks) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID user = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", user, "delete-confirm@example.test", encoder.encode("delete-pass"), true);
		var session = request(port, "POST", "/api/auth/login", "{\"email\":\"delete-confirm@example.test\",\"password\":\"delete-pass\"}", null, "application/json", null);
		assertEquals(200, session.statusCode(), session.body());
		String access = JSON.readTree(session.body()).path("accessToken").asText();
		String refresh = JSON.readTree(session.body()).path("refreshToken").asText();
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(access), null, null), 428);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(access), null, null, UUID.randomUUID().toString()), 412);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		UUID sessionId = jdbc.queryForObject("SELECT id FROM auth_sessions WHERE user_id=? AND revoked_at IS NULL", UUID.class, user);
		jdbc.update("UPDATE auth_sessions SET authenticated_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1200)), sessionId);
		var renewed = request(port, "POST", "/api/auth/refresh", "{\"refreshToken\":\"" + refresh + "\"}", null, "application/json", null);
		assertEquals(200, renewed.statusCode(), renewed.body());
		String renewedAccess = JSON.readTree(renewed.body()).path("accessToken").asText();
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(renewedAccess), null, null), 428);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(renewedAccess), null, null, user.toString()), 401);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		String recent = login(port, "delete-confirm@example.test", "delete-pass");
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(recent), null, null, user.toString()).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));

		UUID open = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", open, "delete-open@example.test", encoder.encode("delete-pass"), true);
		String openToken = login(port, "delete-open@example.test", "delete-pass");
		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":false}", bearer(openToken), "application/json", null).statusCode());
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(openToken), null, null).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, open));

		UUID locked = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", locked, "delete-lock@example.test", encoder.encode("delete-pass"), true);
		String lockedToken = login(port, "delete-lock@example.test", "delete-pass");
		locks.arm(locked);
		try {
			assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(lockedToken), null, null).statusCode());
		} finally {
			locks.clear();
		}
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, locked));

		UUID seam = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", seam, "purge-seam@example.test", encoder.encode("delete-pass"), true);
		String seamToken = login(port, "purge-seam@example.test", "delete-pass");
		UUID trashed = note(port, seamToken, "seam");
		trash(port, seamToken, trashed);
		locks.arm(seam);
		try {
			assertEquals(204, request(port, "DELETE", "/api/trash/notes/" + trashed, null, bearer(seamToken), null, null).statusCode());
		} finally {
			locks.clear();
		}
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, trashed));
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(seamToken), null, null).statusCode());

		UUID folderUser = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", folderUser, "folder-seam@example.test", encoder.encode("delete-pass"), true);
		String folderToken = login(port, "folder-seam@example.test", "delete-pass");
		String trashedFolder = folder(port, folderToken, "Seam folder");
		assertEquals(204, request(port, "DELETE", "/api/folders/" + trashedFolder, null, bearer(folderToken), null, null).statusCode());
		locks.arm(folderUser);
		try {
			assertEquals(204, request(port, "DELETE", "/api/trash/folders/" + trashedFolder, null, bearer(folderToken), null, null).statusCode());
		} finally {
			locks.clear();
		}
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=?", Integer.class, UUID.fromString(trashedFolder)));
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(folderToken), null, null).statusCode());

		UUID upper = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", upper, "delete-upper@example.test", encoder.encode("delete-pass"), true);
		String upperToken = login(port, "delete-upper@example.test", "delete-pass");
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(upperToken), null, null, upper.toString().toUpperCase(java.util.Locale.ROOT)).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, upper));
	}

	static void assertClosedGrace(int port, JdbcTemplate jdbc) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID user = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", user, "grace-past@example.test", encoder.encode("delete-pass"), true);
		String token = login(port, "grace-past@example.test", "delete-pass");
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(token), null, null), 428);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":false}", bearer(token), "application/json", null).statusCode());
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(token), null, null).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
	}

	static String[] assertOpenGrace(int port, JdbcTemplate jdbc) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID open = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", open, "grace-off@example.test", encoder.encode("delete-pass"), true);
		String openToken = login(port, "grace-off@example.test", "delete-pass");
		assertEquals(200, request(port, "PATCH", "/api/me", "{\"noStressMode\":false}", bearer(openToken), "application/json", null).statusCode());
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(openToken), null, null).statusCode());
		UUID user = UUID.randomUUID();
		String email = "grace-open@example.test";
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", user, email, encoder.encode("delete-pass"), true);
		var login = request(port, "POST", "/api/auth/login", "{\"email\":\"" + email + "\",\"password\":\"delete-pass\"}", null, "application/json", null);
		assertEquals(200, login.statusCode(), login.body());
		var session = JSON.readTree(login.body());
		String token = session.path("accessToken").asText();
		String refresh = session.path("refreshToken").asText();
		assertEquals(200, request(port, "PATCH", "/api/me", "{\"displayName\":\"Grace Unconfirmed Name\"}", bearer(token), "application/json", null).statusCode());
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(token), null, null, UUID.randomUUID().toString()), 412);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(token), null, null).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
		return new String[] {email, user.toString(), token, refresh, "Grace Unconfirmed Name"};
	}

	static void assertStaleDuringGrace(int port, JdbcTemplate jdbc) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID user = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", user, "grace-stale@example.test", encoder.encode("delete-pass"), true);
		String token = login(port, "grace-stale@example.test", "delete-pass");
		UUID sessionId = jdbc.queryForObject("SELECT id FROM auth_sessions WHERE user_id=? AND revoked_at IS NULL", UUID.class, user);
		jdbc.update("UPDATE auth_sessions SET authenticated_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(1200)), sessionId);
		assertProblem(request(port, "DELETE", "/api/me", null, bearer(token), null, null), 401);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_users WHERE id=?", Integer.class, user));
	}

	static void verifyPostgresRaces(int port, JdbcTemplate jdbc, TrashPurge purge) throws Exception {
		var encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
		UUID user = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified,no_stress_mode) VALUES (?,?,?,?,?)", user, "purge-race@example.test", encoder.encode("race-pass"), true, false);
		String token = login(port, "purge-race@example.test", "race-pass");
		UUID first = note(port, token, "race-1");
		UUID second = note(port, token, "race-2");
		Instant lease = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(120);
		UUID firstFile = UUID.randomUUID();
		UUID secondFile = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				firstFile, user, "IMAGE", "image/png", 3L, "1".repeat(64), first, "READY", "reader/files/final/" + firstFile, Timestamp.from(lease), Timestamp.from(lease));
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				secondFile, user, "IMAGE", "image/png", 3L, "2".repeat(64), second, "READY", "reader/files/final/" + secondFile, Timestamp.from(lease), Timestamp.from(lease));
		trash(port, token, first);
		trash(port, token, second);
		Timestamp old = Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS));
		jdbc.update("UPDATE notes SET deleted_at=? WHERE id IN (?,?)", old, first, second);
		var pool = Executors.newFixedThreadPool(2);
		try {
			var one = pool.submit(() -> { purge.purge(); return null; });
			var two = pool.submit(() -> { purge.purge(); return null; });
			one.get(20, TimeUnit.SECONDS);
			two.get(20, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id IN (?,?)", Integer.class, first, second));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, "reader/files/final/" + firstFile));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM file_deletions WHERE object_key=?", Integer.class, "reader/files/final/" + secondFile));

		UUID contested = note(port, token, "contested");
		trash(port, token, contested);
		jdbc.update("UPDATE notes SET deleted_at=? WHERE id=?", old, contested);
		var restore = HTTP.sendAsync(requestBuilder(port, "POST", "/api/trash/notes/" + contested + "/restore", null, bearer(token), null, null), HttpResponse.BodyHandlers.ofString());
		var purged = pool.isShutdown() ? Executors.newSingleThreadExecutor() : null;
		var worker = Executors.newSingleThreadExecutor();
		try {
			var job = worker.submit(() -> { purge.purge(); return null; });
			var restored = restore.get(20, TimeUnit.SECONDS);
			job.get(20, TimeUnit.SECONDS);
			assertTrue(restored.statusCode() == 200 || restored.statusCode() == 404, restored.body());
			if (restored.statusCode() == 200) {
				assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NULL", Integer.class, contested));
			} else {
				assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, contested));
			}
		} finally {
			worker.shutdownNow();
			if (purged != null) purged.shutdownNow();
		}

		UUID older = note(port, token, "older");
		trash(port, token, older);
		String snapshot = JSON.readTree(request(port, "POST", "/api/trash/empty-token", null, bearer(token), null, null).body()).path("token").asText();
		UUID fresh = note(port, token, "fresh-race");
		var emptying = HTTP.sendAsync(requestBuilder(port, "DELETE", "/api/trash", null, bearer(token), null, snapshot), HttpResponse.BodyHandlers.ofString());
		var trashing = HTTP.sendAsync(requestBuilder(port, "DELETE", "/api/notes/" + fresh, null, bearer(token), null, null), HttpResponse.BodyHandlers.ofString());
		var emptied = emptying.get(20, TimeUnit.SECONDS);
		var trashed = trashing.get(20, TimeUnit.SECONDS);
		assertEquals(204, emptied.statusCode(), emptied.body());
		assertEquals(204, trashed.statusCode(), trashed.body());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, older));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NOT NULL", Integer.class, fresh));
		assertEquals(204, request(port, "DELETE", "/api/me", null, bearer(token), null, null, user.toString()).statusCode());
	}

	private static UUID note(int port, String token, String content) throws Exception {
		var created = request(port, "POST", "/api/notes", "{\"content\":\"" + content + "\"}", bearer(token), "application/json", null);
		assertEquals(201, created.statusCode(), created.body());
		return UUID.fromString(JSON.readTree(created.body()).path("id").asText());
	}

	private static void trash(int port, String token, UUID id) throws Exception {
		assertEquals(204, request(port, "DELETE", "/api/notes/" + id, null, bearer(token), null, null).statusCode());
	}

	private static String folder(int port, String token, String name) throws Exception {
		var created = request(port, "POST", "/api/folders", "{\"name\":\"" + name + "\"}", bearer(token), "application/json", null);
		assertEquals(201, created.statusCode(), created.body());
		return JSON.readTree(created.body()).path("id").asText();
	}

	private static String digest(String token) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
	}

	private static HttpRequest requestBuilder(int port, String method, String path, String body, String authorization, String contentType, String confirm) {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (authorization != null) builder.header("Authorization", authorization);
		if (contentType != null) builder.header("Content-Type", contentType);
		if (confirm != null) builder.header("X-Confirm-Delete", confirm);
		return builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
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
		var removed = request(port, "DELETE", location, null, basic, null, null);
		assertProblem(removed, 403);
		assertEquals("legacy text", jdbc.queryForObject("SELECT content FROM notes WHERE id=? AND owner=? AND deleted_at IS NULL", String.class, id, username));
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
		return request(port, method, path, body, authorization, contentType, ifMatch, null);
	}

	private static HttpResponse<String> request(int port, String method, String path, String body, String authorization, String contentType, String ifMatch, String confirm) throws Exception {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
		if (authorization != null) builder.header("Authorization", authorization);
		if (contentType != null) builder.header("Content-Type", contentType);
		if (ifMatch != null) builder.header("If-Match", ifMatch);
		if (confirm != null) builder.header("X-Confirm-Delete", confirm);
		return HTTP.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
	}

	private static void assertProblem(HttpResponse<String> response, int expectedStatus) {
		assertEquals(expectedStatus, response.statusCode(), response.body());
		assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"), response.body());
		assertTrue(response.body().contains("\"type\":\"about:blank\""), response.body());
		assertTrue(response.body().contains("\"status\":" + expectedStatus), response.body());
	}
}
