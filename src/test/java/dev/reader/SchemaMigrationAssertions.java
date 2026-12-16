package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.UUID;
import java.sql.Timestamp;
import java.time.Instant;
import org.flywaydb.core.Flyway;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

final class SchemaMigrationAssertions {
	private SchemaMigrationAssertions() {}

	static void verify(String url, String username, String password) {
		var source = new DriverManagerDataSource(url, username, password);
		var jdbc = new JdbcTemplate(source);
		Flyway.configure().dataSource(source).target("1").load().migrate();
		UUID oldId = UUID.randomUUID();
		jdbc.update("INSERT INTO notes (id, owner, content) VALUES (?, ?, ?)", oldId, "legacy-user", "legacy content");
		Flyway flyway = Flyway.configure().dataSource(source).target("5").load();
		flyway.migrate();
		UUID oldOwner = UUID.randomUUID(), secondOwner = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users(id,email) VALUES(?,?)", oldOwner, "migration-folder-one@example.test");
		jdbc.update("INSERT INTO reader_users(id,email) VALUES(?,?)", secondOwner, "migration-folder-two@example.test");
		UUID a = UUID.fromString("00000000-0000-0000-0000-000000000001"), z = UUID.fromString("00000000-0000-0000-0000-000000000002"), child = UUID.randomUUID(), other = UUID.randomUUID();
		jdbc.update("INSERT INTO folders(id,owner_user_id,name) VALUES(?,?,?)", z, oldOwner, "Same");
		jdbc.update("INSERT INTO folders(id,owner_user_id,name) VALUES(?,?,?)", a, oldOwner, "Same");
		jdbc.update("INSERT INTO folders(id,owner_user_id,parent_id,name) VALUES(?,?,?,?)", child, oldOwner, a, "Child");
		jdbc.update("INSERT INTO folders(id,owner_user_id,name) VALUES(?,?,?)", other, secondOwner, "Same");
		flyway = Flyway.configure().dataSource(source).load();
		flyway.migrate();
		assertTrue(Arrays.stream(flyway.info().applied()).anyMatch(migration -> "6".equals(migration.getVersion().getVersion())));
		assertTrue(Arrays.stream(flyway.info().applied()).anyMatch(migration -> "9".equals(migration.getVersion().getVersion())));
		assertTrue(Arrays.stream(flyway.info().applied()).anyMatch(migration -> "10".equals(migration.getVersion().getVersion())));
		assertEquals(0, jdbc.queryForObject("SELECT sort_position FROM folders WHERE id=?", Integer.class, a));
		assertEquals(1, jdbc.queryForObject("SELECT sort_position FROM folders WHERE id=?", Integer.class, z));
		assertEquals(0, jdbc.queryForObject("SELECT sort_position FROM folders WHERE id=?", Integer.class, child));
		assertEquals(0, jdbc.queryForObject("SELECT sort_position FROM folders WHERE id=?", Integer.class, other));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE color IS NOT NULL OR icon IS NOT NULL", Integer.class));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM folders WHERE id=? AND deleted_at IS NULL AND trash_root_id IS NULL AND trash_seq IS NULL", Integer.class, a));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE folders SET deleted_at=CURRENT_TIMESTAMP WHERE id=?", a));
		UUID pendingId = UUID.randomUUID();
		jdbc.update("INSERT INTO auth_challenges(id,purpose,token_hash,expires_at,pending_email,pending_subject) VALUES(?,?,?,?,?,?)", pendingId, "GOOGLE_EMAIL_CONFIRMATION", "f".repeat(64), java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(60)), "pending@example.test", "synthetic-subject");
		assertEquals("synthetic-subject", jdbc.queryForObject("SELECT pending_subject FROM auth_challenges WHERE id=?", String.class, pendingId));
		jdbc.update("DELETE FROM auth_challenges WHERE id=?", pendingId);
		assertEquals("legacy content", jdbc.queryForObject("SELECT content FROM notes WHERE id=? AND owner=? AND owner_user_id IS NULL", String.class, oldId, "legacy-user"));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND version=1 AND created_at IS NOT NULL AND updated_at IS NOT NULL", Integer.class, oldId));
		assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT no_stress_mode FROM reader_users WHERE id=?", Boolean.class, oldOwner));
		assertEquals(0L, jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, oldOwner));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND deleted_at IS NULL AND trash_seq IS NULL", Integer.class, oldId));
		assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT no_stress_mode FROM reader_users WHERE id=?", Boolean.class, secondOwner));
		UUID user = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id, email, email_verified) VALUES (?, ?, ?)", user, "alice@example.test", true);
		assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT no_stress_mode FROM reader_users WHERE id=?", Boolean.class, user));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO reader_users (id, email) VALUES (?, ?)", UUID.randomUUID(), "alice@example.test"));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO reader_users (id, email) VALUES (?, ?)", UUID.randomUUID(), "ALICE@EXAMPLE.TEST"));
		jdbc.update("INSERT INTO external_identities (id, user_id, provider, subject) VALUES (?, ?, ?, ?)", UUID.randomUUID(), user, "google", "subject-one");
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO external_identities (id, user_id, provider, subject) VALUES (?, ?, ?, ?)", UUID.randomUUID(), user, "google", "subject-one"));
		UUID session = UUID.randomUUID();
		Timestamp now = Timestamp.from(Instant.now());
		jdbc.update("INSERT INTO auth_sessions (id, user_id, access_hash, refresh_hash, authenticated_at, access_expires_at, idle_expires_at, absolute_expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", session, user, "a".repeat(64), "b".repeat(64), now, now, now, now);
		jdbc.update("INSERT INTO used_refresh_tokens (token_hash, session_id, used_at) VALUES (?, ?, ?)", "c".repeat(64), session, now);
		jdbc.update("INSERT INTO auth_challenges (id, user_id, purpose, token_hash, expires_at) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), user, "PASSWORD_RESET", "d".repeat(64), now);
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO auth_challenges (id, user_id, purpose, token_hash, expires_at) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), user, "INVALID", "e".repeat(64), now));
		UUID modernNote = UUID.randomUUID();
		jdbc.update("INSERT INTO notes (id, owner_user_id, content) VALUES (?, ?, ?)", modernNote, user, "modern content");
		UUID linkedFile = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,note_id,state,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
				linkedFile, user, "IMAGE", "image/png", 10L, "a".repeat(64), modernNote, "READY", "reader/files/final/" + linkedFile, now, now);
		jdbc.update("DELETE FROM notes WHERE id=?", modernNote);
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM reader_files WHERE id=? AND note_id IS NULL", Integer.class, linkedFile));
		jdbc.update("DELETE FROM reader_files WHERE id=?", linkedFile);
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO notes (id, content) VALUES (?, ?)", UUID.randomUUID(), "no owner"));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO notes (id, owner, owner_user_id, content) VALUES (?, ?, ?, ?)", UUID.randomUUID(), "legacy", user, "two owners"));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO notes (id, owner_user_id, content) VALUES (?, ?, ?)", UUID.randomUUID(), UUID.randomUUID(), "unknown owner"));
		verifyFolderConstraints(jdbc, user);
		jdbc.update("DELETE FROM reader_users WHERE id=?", user);
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE owner_user_id=?", Integer.class, user));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE id=?", Integer.class, session));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM used_refresh_tokens WHERE session_id=?", Integer.class, session));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM external_identities WHERE user_id=?", Integer.class, user));
		assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_challenges WHERE user_id=?", Integer.class, user));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=? AND owner=?", Integer.class, oldId, "legacy-user"));
	}

	private static void verifyFolderConstraints(JdbcTemplate jdbc, UUID owner) {
		UUID other = UUID.randomUUID();
		UUID folder = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users (id, email) VALUES (?, ?)", other, "other-folder-owner@example.test");
		jdbc.update("INSERT INTO folders (id, owner_user_id, name, sort_position) VALUES (?, ?, ?, ?)", folder, owner, "Root", 0);
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE folders SET sort_position=-1 WHERE id=?", folder));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
			"INSERT INTO folders (id, owner_user_id, parent_id, name, sort_position) VALUES (?, ?, ?, ?, ?)", UUID.randomUUID(), other, folder, "Foreign", 0));
		assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
				"UPDATE folders SET parent_id=? WHERE id=?", folder, folder));
		jdbc.update("DELETE FROM reader_users WHERE id=?", other);
	}
}
