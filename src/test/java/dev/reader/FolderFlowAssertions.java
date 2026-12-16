package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class FolderFlowAssertions {

	private static final String FOLDERS = "/api/folders";
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final HttpResponse.BodyHandler<String> BODY = HttpResponse.BodyHandlers.ofString();
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private FolderFlowAssertions() {}

	static void verify(int port, JdbcTemplate jdbc, ProductSessions sessions) throws Exception {
		String alice = account(jdbc, sessions, "alice-folders@example.test");
		String bob = account(jdbc, sessions, "bob-folders@example.test");
		var anonymous = send(port, null, "GET", FOLDERS, null);
		problem(401, anonymous);
		assertEquals("Bearer", anonymous.headers().firstValue("WWW-Authenticate").orElseThrow());
		assertTrue(ids(send(port, alice, "GET", FOLDERS, null)).isEmpty());

		String root = create(port, alice, "  Alpha 🌱  ", null);
		String child = create(port, alice, "Beta", root.toUpperCase(Locale.ROOT));
		String leaf = create(port, alice, "Gamma", child);
		assertPositions(jdbc, root);
		String foreign = create(port, bob, "Private", null);
		String missing = UUID.randomUUID().toString();
		assertFolder(send(port, alice, "GET", FOLDERS + "/" + root.toUpperCase(Locale.ROOT), null), 200, root, "Alpha 🌱", null);
		var customized = send(port, alice, "PATCH", FOLDERS + "/" + root, "{\"color\":\"#a1b2c3\",\"icon\":\"folder-star\"}");
		assertEquals("#A1B2C3", JSON.readTree(customized.body()).path("color").asText());
		assertEquals("folder-star", JSON.readTree(customized.body()).path("icon").asText());
		assertEquals(400, send(port, alice, "PATCH", FOLDERS + "/" + root, "{\"color\":\"red\"}").statusCode());
		assertEquals(400, send(port, alice, "PATCH", FOLDERS + "/" + root, "{\"icon\":\"Upper\"}").statusCode());
		assertFolder(send(port, alice, "PATCH", FOLDERS + "/" + root, "{\"color\":null,\"icon\":null}"), 200, root, "Alpha 🌱", null);
		var listing = send(port, alice, "GET", FOLDERS, null);
		assertEquals(200, listing.statusCode());
		assertEquals(List.of(root), ids(listing));
		assertEquals(List.of(foreign), ids(send(port, bob, "GET", FOLDERS, null)));
		assertEquals(List.of(child), ids(send(port, alice, "GET", FOLDERS + "?parentId=" + root, null)));
		assertEquals(List.of(leaf), ids(send(port, alice, "GET", FOLDERS + "?parentId=" + child, null)));
		assertTrue(ids(send(port, alice, "GET", FOLDERS + "?parentId=" + leaf, null)).isEmpty());
		assertEquals(1, JSON.readTree(send(port, alice, "GET", FOLDERS + "?page=1&size=1", null).body()).path("page").asInt());
		for (String query : List.of("?page=-1", "?size=0", "?size=101", "?page=0&page=1", "?size=1&size=2", "?parentId=", "?unknown=x")) problem(400, send(port, alice, "GET", FOLDERS + query, null));
		problem(404, send(port, alice, "GET", FOLDERS + "?parentId=" + foreign, null));

		String absent = send(port, alice, "GET", FOLDERS + "/" + missing, null).body();
		assertEquals(absent, send(port, alice, "GET", FOLDERS + "/" + foreign, null).body());
		problem(404, send(port, alice, "PATCH", FOLDERS + "/" + foreign, "{\"name\":\"Renamed\"}"));
		problem(404, send(port, alice, "DELETE", FOLDERS + "/" + foreign, null));
		problem(404, send(port, alice, "POST", FOLDERS, folderBody("Invalid parent", foreign)));
		problem(404, send(port, alice, "PUT", FOLDERS + "/" + child + "/parent", parentBody(foreign)));
		problem(404, send(port, alice, "PUT", FOLDERS + "/" + foreign + "/parent", parentBody(root)));
		problem(404, send(port, alice, "POST", FOLDERS, folderBody("Missing parent", missing)));

		for (String body : List.of("{\"name\":42}", "{\"name\":\"   \"}", "{\"name\":\"" + "a".repeat(201) + "\"}",
				"{\"name\":\"\\u0000\"}", "{\"name\":\"\\ud800\"}", "{\"name\":\"a\",\"ownerId\":\"" + foreign + "\"}",
				"{\"name\":\"a\",\"parentId\":42}", "{\"name\":\"a\",\"parentId\":\"1-1-1-1-1\"}")) {
			problem(400, send(port, alice, "POST", FOLDERS, body));
		}
		problem(400, send(port, alice, "GET", FOLDERS + "/1-1-1-1-1", null));
		problem(400, send(port, alice, "PATCH", FOLDERS + "/" + child, parentBody(null)));
		problem(400, send(port, alice, "PATCH", FOLDERS + "/" + child, "{}"));
		problem(400, send(port, alice, "PATCH", FOLDERS + "/" + child, "{\"name\":\"Changed\",\"extra\":true}"));
		problem(400, send(port, alice, "PUT", FOLDERS + "/" + child + "/parent", "{}"));
		problem(400, send(port, alice, "PUT", FOLDERS + "/" + child + "/parent", "{\"parentId\":null,\"extra\":true}"));

		problem(409, send(port, alice, "PUT", FOLDERS + "/" + root + "/parent", parentBody(root)));
		problem(409, send(port, alice, "PUT", FOLDERS + "/" + root + "/parent", parentBody(leaf)));
		assertFolder(send(port, alice, "PATCH", FOLDERS + "/" + child, "{\"name\":\"Renamed\"}"), 200, child, "Renamed", root);
		assertFolder(send(port, alice, "PUT", FOLDERS + "/" + child + "/parent", parentBody(null)), 200, child, "Renamed", null);
		assertPositions(jdbc, child);
		assertFolder(send(port, alice, "PUT", FOLDERS + "/" + child + "/parent", parentBody(null)), 200, child, "Renamed", null);
		assertFolder(send(port, alice, "GET", FOLDERS + "/" + leaf, null), 200, leaf, "Gamma", child);
		assertEquals(204, send(port, alice, "DELETE", FOLDERS + "/" + root, null).statusCode());
		assertPositions(jdbc, child);
		problem(404, send(port, alice, "DELETE", FOLDERS + "/" + root, null));

		String otherRoot = create(port, alice, "Second root", null);
		String thirdRoot = create(port, alice, "Third root", null);
		UUID aliceId = jdbc.queryForObject("SELECT owner_user_id FROM folders WHERE id=?", UUID.class, UUID.fromString(child));
		JsonNode firstPage = JSON.readTree(send(port, alice, "GET", FOLDERS + "?page=0&size=1", null).body());
		assertEquals(1, firstPage.path("items").size());
		assertTrue(firstPage.path("hasNext").asBoolean());
		JsonNode emptyPage = JSON.readTree(send(port, alice, "GET", FOLDERS + "?page=9&size=1", null).body());
		assertTrue(emptyPage.path("items").isEmpty());
		assertTrue(!emptyPage.path("hasNext").asBoolean());
		assertEquals(200, send(port, alice, "PUT", FOLDERS + "/" + thirdRoot + "/position", "{\"position\":0}").statusCode());
		assertPositions(jdbc, thirdRoot);
		assertEquals(thirdRoot, ids(send(port, alice, "GET", FOLDERS + "?size=100", null)).getFirst());
		assertEquals(400, send(port, alice, "PUT", FOLDERS + "/" + thirdRoot + "/position", "{\"position\":1.5}").statusCode());
		assertEquals(400, send(port, alice, "PUT", FOLDERS + "/" + thirdRoot + "/position", "{\"position\":10}").statusCode());
		assertConcurrentMoves(port, alice, child, otherRoot);
		assertConcurrentCreateAndDelete(port, alice);
		assertFolderTrash(port, jdbc, alice);

		assertEquals(204, send(port, alice, "DELETE", "/api/me", null, aliceId.toString()).statusCode());
		problem(401, send(port, alice, "GET", FOLDERS, null));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE owner_user_id=?", Integer.class, aliceId));
		assertEquals(List.of(foreign), ids(send(port, bob, "GET", FOLDERS, null)));
	}

	private static void assertFolderTrash(int port, JdbcTemplate jdbc, String token) throws Exception {
		String live = create(port, token, "Live parent", null);
		String keep = create(port, token, "Keep", live);
		String root = create(port, token, "Trash root", live);
		String child = create(port, token, "Trash child", root);
		String separate = create(port, token, "Separate", child);
		String leaf = create(port, token, "Trash leaf", child);
		UUID owner = jdbc.queryForObject("SELECT owner_user_id FROM folders WHERE id=?", UUID.class, UUID.fromString(root));
		long before = jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, owner);
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + separate, null).statusCode());
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + root, null).statusCode());
		long shared = jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, owner);
		assertEquals(before + 2, shared);
		assertEquals(shared, jdbc.queryForObject("SELECT trash_seq FROM folders WHERE id=?", Long.class, UUID.fromString(root)));
		assertEquals(shared, jdbc.queryForObject("SELECT trash_seq FROM folders WHERE id=?", Long.class, UUID.fromString(child)));
		assertEquals(shared, jdbc.queryForObject("SELECT trash_seq FROM folders WHERE id=?", Long.class, UUID.fromString(leaf)));
		assertEquals(before + 1, jdbc.queryForObject("SELECT trash_seq FROM folders WHERE id=?", Long.class, UUID.fromString(separate)));
		assertEquals(UUID.fromString(root), jdbc.queryForObject("SELECT trash_root_id FROM folders WHERE id=?", UUID.class, UUID.fromString(leaf)));
		assertEquals(UUID.fromString(separate), jdbc.queryForObject("SELECT trash_root_id FROM folders WHERE id=?", UUID.class, UUID.fromString(separate)));
		for (String id : List.of(root, child, leaf, separate)) {
			problem(404, send(port, token, "GET", FOLDERS + "/" + id, null));
			problem(404, send(port, token, "GET", FOLDERS + "?parentId=" + id, null));
		}
		assertEquals(List.of(keep), ids(send(port, token, "GET", FOLDERS + "?parentId=" + live, null)));
		assertTrue(!ids(send(port, token, "GET", FOLDERS + "?size=100", null)).contains(root));
		assertPositions(jdbc, keep);
		problem(404, send(port, token, "DELETE", FOLDERS + "/" + root, null));
		assertEquals(shared, jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, owner));
		JsonNode listed = trashItem(port, token, root);
		assertEquals("FOLDER", listed.path("type").asText());
		assertEquals("Trash root", listed.path("name").asText());
		assertTrue(listed.path("content").isNull());
		java.time.Instant deletedAt = java.time.Instant.parse(listed.path("deletedAt").asText());
		assertEquals(deletedAt.plus(30, java.time.temporal.ChronoUnit.DAYS), java.time.Instant.parse(listed.path("purgeAt").asText()));
		assertEquals(null, trashItem(port, token, child));

		var restored = send(port, token, "POST", "/api/trash/folders/" + root + "/restore", null);
		assertFolder(restored, 200, root, "Trash root", live);
		assertEquals(jdbc.queryForObject("SELECT COUNT(*)-1 FROM folders WHERE owner_user_id=? AND parent_id=? AND deleted_at IS NULL", Integer.class, owner, UUID.fromString(live)),
				JSON.readTree(restored.body()).path("position").asInt());
		assertFolder(send(port, token, "GET", FOLDERS + "/" + leaf, null), 200, leaf, "Trash leaf", child);
		problem(404, send(port, token, "GET", FOLDERS + "/" + separate, null));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id IN (?,?,?) AND (deleted_at IS NOT NULL OR trash_seq IS NOT NULL)", Integer.class,
				UUID.fromString(root), UUID.fromString(child), UUID.fromString(leaf)));

		String doomed = create(port, token, "Doomed parent", null);
		String moved = create(port, token, "Moved root", doomed);
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + moved, null).statusCode());
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + doomed, null).statusCode());
		var toRoot = send(port, token, "POST", "/api/trash/folders/" + moved + "/restore", null);
		assertFolder(toRoot, 200, moved, "Moved root", null);
		assertEquals(jdbc.queryForObject("SELECT COUNT(*)-1 FROM folders WHERE owner_user_id=? AND parent_id IS NULL AND deleted_at IS NULL", Integer.class, owner),
				JSON.readTree(toRoot.body()).path("position").asInt());
		problem(404, send(port, token, "GET", FOLDERS + "/" + doomed, null));

		String outer = create(port, token, "Outer", null);
		String inner = create(port, token, "Inner", outer);
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + outer, null).statusCode());
		JsonNode nested = problem(409, send(port, token, "POST", "/api/trash/folders/" + inner + "/restore", null));
		assertEquals("The folder is inside another folder in the trash.", nested.path("detail").asText());
		assertTrue(!nested.path("detail").asText().contains("sign-in"));
		problem(404, send(port, token, "GET", FOLDERS + "/" + inner, null));
		assertEquals(UUID.fromString(outer), jdbc.queryForObject("SELECT trash_root_id FROM folders WHERE id=?", UUID.class, UUID.fromString(inner)));

		String purgeRoot = create(port, token, "Purge root", null);
		String mid = create(port, token, "Purge mid", purgeRoot);
		String survivor = create(port, token, "Survivor", mid);
		String gone = create(port, token, "Gone", mid);
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + survivor, null).statusCode());
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + purgeRoot, null).statusCode());
		problem(428, send(port, token, "DELETE", "/api/trash/folders/" + purgeRoot, null));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=? AND deleted_at IS NOT NULL", Integer.class, UUID.fromString(purgeRoot)));
		problem(412, send(port, token, "DELETE", "/api/trash/folders/" + purgeRoot, null, UUID.randomUUID().toString()));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=?", Integer.class, UUID.fromString(gone)));
		assertEquals(204, send(port, token, "DELETE", "/api/trash/folders/" + purgeRoot, null, purgeRoot.toUpperCase(Locale.ROOT)).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id IN (?,?,?)", Integer.class, UUID.fromString(purgeRoot), UUID.fromString(mid), UUID.fromString(gone)));
		assertEquals(null, jdbc.queryForObject("SELECT parent_id FROM folders WHERE id=?", UUID.class, UUID.fromString(survivor)));
		assertEquals(UUID.fromString(survivor), jdbc.queryForObject("SELECT trash_root_id FROM folders WHERE id=?", UUID.class, UUID.fromString(survivor)));
		problem(404, send(port, token, "GET", FOLDERS + "/" + survivor, null));
		assertEquals("Survivor", trashItem(port, token, survivor).path("name").asText());
		problem(404, send(port, token, "DELETE", "/api/trash/folders/" + purgeRoot, null, purgeRoot));

		assertEquals(200, send(port, token, "PATCH", "/api/me", "{\"noStressMode\":false}").statusCode());
		String open = create(port, token, "Open root", null);
		String openChild = create(port, token, "Open child", open);
		assertEquals(204, send(port, token, "DELETE", FOLDERS + "/" + open, null).statusCode());
		assertEquals(204, send(port, token, "DELETE", "/api/trash/folders/" + open, null).statusCode());
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id IN (?,?)", Integer.class, UUID.fromString(open), UUID.fromString(openChild)));
		assertEquals(200, send(port, token, "PATCH", "/api/me", "{\"noStressMode\":true}").statusCode());
	}

	private static JsonNode trashItem(int port, String token, String id) throws Exception {
		var response = send(port, token, "GET", "/api/trash?size=100", null);
		assertEquals(200, response.statusCode(), response.body());
		for (JsonNode item : JSON.readTree(response.body()).path("items")) if (id.equals(item.path("id").asText())) return item;
		return null;
	}

	private static void assertConcurrentMoves(int port, String token, String left, String right) throws Exception {
		var moveLeft = HTTP.sendAsync(request(port, token, "PUT", FOLDERS + "/" + left + "/parent", parentBody(right)), BODY);
		var moveRight = HTTP.sendAsync(request(port, token, "PUT", FOLDERS + "/" + right + "/parent", parentBody(left)), BODY);
		var one = moveLeft.get(15, TimeUnit.SECONDS);
		var two = moveRight.get(15, TimeUnit.SECONDS);
		assertEquals(List.of(200, 409), List.of(one.statusCode(), two.statusCode()).stream().sorted().toList());
		String stillRoot = one.statusCode() == 200 ? right : left;
		assertTrue(JSON.readTree(send(port, token, "GET", FOLDERS + "/" + stillRoot, null).body()).path("parentId").isNull());
	}

	private static void assertConcurrentCreateAndDelete(int port, String token) throws Exception {
		String parent = create(port, token, "Contested root", null);
		var creation = HTTP.sendAsync(request(port, token, "POST", FOLDERS, folderBody("New child", parent)), BODY);
		var deletion = HTTP.sendAsync(request(port, token, "DELETE", FOLDERS + "/" + parent, null), BODY);
		var created = creation.get(15, TimeUnit.SECONDS);
		var deleted = deletion.get(15, TimeUnit.SECONDS);
		if (created.statusCode() == 201) {
			assertEquals(204, deleted.statusCode(), deleted.body());
			String child = created.headers().firstValue("Location").orElseThrow();
			problem(404, send(port, token, "GET", child, null));
		} else {
			problem(404, created);
			assertEquals(204, deleted.statusCode());
			problem(404, send(port, token, "GET", FOLDERS + "/" + parent, null));
		}
	}

	private static void assertPositions(JdbcTemplate jdbc, String folderId) {
		UUID owner = jdbc.queryForObject("SELECT owner_user_id FROM folders WHERE id=?", UUID.class, UUID.fromString(folderId));
		List<int[]> groups = jdbc.query("SELECT COUNT(*),MIN(sort_position),MAX(sort_position),COUNT(DISTINCT sort_position) FROM folders WHERE owner_user_id=? AND deleted_at IS NULL GROUP BY parent_id",
			(rs, row) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)}, owner);
		for (int[] group : groups) {
			assertEquals(0, group[1]);
			assertEquals(group[0] - 1, group[2]);
			assertEquals(group[0], group[3]);
		}
	}

	private static String account(JdbcTemplate jdbc, ProductSessions sessions, String email) {
		String password = "synthetic-folder-password";
		String hash = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8().encode(password);
		jdbc.update("INSERT INTO reader_users (id,email,password_hash,email_verified) VALUES (?,?,?,?)", UUID.randomUUID(), email, hash, true);
		return sessions.login(email, password).accessToken();
	}

	private static String create(int port, String token, String name, String parent) throws Exception {
		var created = send(port, token, "POST", FOLDERS, folderBody(name, parent));
		String id = JSON.readTree(created.body()).path("id").asText();
		assertEquals(201, created.statusCode(), created.body());
		assertEquals(FOLDERS + "/" + UUID.fromString(id), created.headers().firstValue("Location").orElseThrow());
		assertFolder(created, 201, id, name.strip(), parent == null ? null : UUID.fromString(parent).toString());
		return id;
	}

	private static List<String> ids(HttpResponse<String> response) {
		assertEquals(200, response.statusCode());
		JsonNode list = JSON.readTree(response.body());
		assertTrue(list.path("items").isArray());
		return list.path("items").valueStream().map(folder -> folder.path("id").asText()).toList();
	}

	private static void assertFolder(HttpResponse<String> response, int status, String id, String name, String parent) {
		assertEquals(status, response.statusCode(), response.body());
		JsonNode folder = JSON.readTree(response.body());
		assertEquals(6, folder.size(), response.body());
		assertEquals(id, folder.path("id").asText());
		assertEquals(name, folder.path("name").asText());
		if (parent == null) {
			assertTrue(folder.path("parentId").isNull());
		} else {
			assertEquals(parent, folder.path("parentId").asText());
		}
		assertTrue(folder.has("color"));
		assertTrue(folder.has("icon"));
		assertTrue(folder.path("position").isInt());
	}

	private static JsonNode problem(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.body());
		assertEquals("application/problem+json", response.headers().firstValue("Content-Type").orElseThrow());
		JsonNode problem = JSON.readTree(response.body());
		assertEquals(status, problem.path("status").asInt());
		return problem;
	}

	private static String parentBody(String parent) {
		return "{\"parentId\":" + JSON.writeValueAsString(parent) + "}";
	}

	private static String folderBody(String name, String parent) {
		var body = JSON.createObjectNode().put("name", name);
		if (parent != null) {
			body.put("parentId", parent);
		}
		return body.toString();
	}

	private static HttpResponse<String> send(int port, String token, String method, String path, String body) throws Exception {
		return send(port, token, method, path, body, null);
	}

	private static HttpResponse<String> send(int port, String token, String method, String path, String body, String confirm) throws Exception {
		return HTTP.send(request(port, token, method, path, body, confirm), BODY);
	}

	private static HttpRequest request(int port, String token, String method, String path, String body) {
		return request(port, token, method, path, body, null);
	}

	private static HttpRequest request(int port, String token, String method, String path, String body, String confirm) {
		var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(12));
		if (token != null) {
			builder.header("Authorization", "Bearer " + token);
		}
		if (confirm != null) {
			builder.header("X-Confirm-Delete", confirm);
		}
		if (body != null) {
			builder.header("Content-Type", "application/json");
		}
		return builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
	}
}
