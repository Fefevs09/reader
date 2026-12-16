package dev.reader;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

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
}
