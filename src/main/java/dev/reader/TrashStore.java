package dev.reader;

import java.util.UUID;
import java.util.List;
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

	/** Caller holds the account lock and has already checked confirmation. False when the folder is not a trash root of this account. */
	static boolean deleteFolder(JdbcTemplate jdbc, UUID owner, UUID root) {
		if (jdbc.queryForList("SELECT id FROM folders WHERE owner_user_id=? AND id=? AND trash_root_id=id", UUID.class, owner, root).isEmpty()) return false;
		List<UUID> survivors = jdbc.query("SELECT id FROM folders WHERE owner_user_id=? AND trash_root_id=id AND id<>? AND parent_id IN (SELECT id FROM folders WHERE owner_user_id=? AND trash_root_id=?)",
				(rs, row) -> rs.getObject(1, UUID.class), owner, root, owner, root);
		for (UUID survivor : survivors) jdbc.update("UPDATE folders SET parent_id=NULL WHERE owner_user_id=? AND id=?", owner, survivor);
		return jdbc.update("DELETE FROM folders WHERE owner_user_id=? AND id=?", owner, root) == 1;
	}
}
