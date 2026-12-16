package dev.reader;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

final class TrashStore {
	private TrashStore() {}

	static int retentionDays(int days) {
		if (days < 1 || days > 3650) throw new IllegalArgumentException("reader.trash.retention-days must be 1..3650");
		return days;
	}

	/** Caller holds the account lock. False when the note is not in this account's trash. */
	static boolean deleteNote(JdbcTemplate jdbc, UUID owner, UUID noteId) {
		if (jdbc.queryForList("SELECT id FROM notes WHERE owner_user_id=? AND id=? AND deleted_at IS NOT NULL", UUID.class, owner, noteId).isEmpty()) {
			return false;
		}
		FileCatalog.retireNote(jdbc, owner, noteId);
		return jdbc.update("DELETE FROM notes WHERE owner_user_id=? AND id=? AND deleted_at IS NOT NULL", owner, noteId) == 1;
	}

	/** Caller holds the account lock and has already checked confirmation. False when the folder is not a trash root of this account. */
	static boolean deleteFolder(JdbcTemplate jdbc, UUID owner, UUID root) {
		if (jdbc.queryForList("SELECT id FROM folders WHERE owner_user_id=? AND id=? AND trash_root_id=id", UUID.class, owner, root).isEmpty()) return false;
		List<UUID> survivors = jdbc.query("SELECT id FROM folders WHERE owner_user_id=? AND trash_root_id=id AND id<>? AND parent_id IN (SELECT id FROM folders WHERE owner_user_id=? AND trash_root_id=?)",
				(rs, row) -> rs.getObject(1, UUID.class), owner, root, owner, root);
		for (UUID survivor : survivors) jdbc.update("UPDATE folders SET parent_id=NULL WHERE owner_user_id=? AND id=?", owner, survivor);
		return jdbc.update("DELETE FROM folders WHERE owner_user_id=? AND id=?", owner, root) == 1;
	}

	static int emptyTokenSeconds(int seconds) {
		if (seconds < 1 || seconds > 3600) throw new IllegalArgumentException("reader.trash.empty-token-seconds must be 1..3600");
		return seconds;
	}

	static long purgeInterval(long millis) {
		if (millis < 1000) throw new IllegalArgumentException("reader.trash.purge-ms must be at least 1000");
		return millis;
	}

	static long purgeInitialDelay(long millis) {
		if (millis < 1000) throw new IllegalArgumentException("reader.trash.purge-initial-delay-ms must be at least 1000");
		return millis;
	}

	record Issued(String token, int count) {}

	/** Caller holds the account lock. The raw token is returned and only its SHA-256 digest is stored. */
	static Issued issue(JdbcTemplate jdbc, UUID owner, int seconds) {
		byte[] raw = new byte[32];
		RANDOM.nextBytes(raw);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		Long seq = jdbc.queryForObject("SELECT trash_seq FROM reader_users WHERE id=?", Long.class, owner);
		if (seq == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		int notes = count(jdbc, "SELECT COUNT(*) FROM notes WHERE owner_user_id=? AND deleted_at IS NOT NULL", owner);
		int folders = count(jdbc, "SELECT COUNT(*) FROM folders WHERE owner_user_id=? AND trash_root_id=id", owner);
		jdbc.update("INSERT INTO trash_empty_tokens(token_hash,owner_user_id,max_trash_seq,item_count,expires_at) VALUES(?,?,?,?,?)",
				digest(token), owner, seq, notes + folders, Timestamp.from(NotesController.now().plusSeconds(seconds)));
		return new Issued(token, notes + folders);
	}

	/** Caller holds the account lock. False when this account has no unexpired token with that digest. */
	static boolean applyToken(JdbcTemplate jdbc, UUID owner, String token, Instant now) {
		List<Long> seqs = jdbc.query("SELECT max_trash_seq FROM trash_empty_tokens WHERE token_hash=? AND owner_user_id=? AND expires_at>?",
				(rs, row) -> rs.getLong(1), digest(token), owner, Timestamp.from(now));
		if (seqs.isEmpty()) return false;
		empty(jdbc, owner, seqs.getFirst());
		return true;
	}

	/** Caller holds the account lock. A null limit removes every trashed note and folder root. */
	static void empty(JdbcTemplate jdbc, UUID owner, Long maxSeq) {
		List<UUID> notes = maxSeq == null
				? jdbc.query("SELECT id FROM notes WHERE owner_user_id=? AND deleted_at IS NOT NULL", (rs, row) -> rs.getObject(1, UUID.class), owner)
				: jdbc.query("SELECT id FROM notes WHERE owner_user_id=? AND deleted_at IS NOT NULL AND trash_seq<=?", (rs, row) -> rs.getObject(1, UUID.class), owner, maxSeq);
		for (UUID id : notes) deleteNote(jdbc, owner, id);
		List<UUID> roots = maxSeq == null
				? jdbc.query("SELECT id FROM folders WHERE owner_user_id=? AND trash_root_id=id", (rs, row) -> rs.getObject(1, UUID.class), owner)
				: jdbc.query("SELECT id FROM folders WHERE owner_user_id=? AND trash_root_id=id AND trash_seq<=?", (rs, row) -> rs.getObject(1, UUID.class), owner, maxSeq);
		for (UUID id : roots) deleteFolder(jdbc, owner, id);
	}

	private static int count(JdbcTemplate jdbc, String sql, UUID owner) {
		Integer value = jdbc.queryForObject(sql, Integer.class, owner);
		if (value == null) throw new IllegalStateException("Trash count query returned no result");
		return value;
	}

	private static String digest(String token) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static final SecureRandom RANDOM = new SecureRandom();
}
