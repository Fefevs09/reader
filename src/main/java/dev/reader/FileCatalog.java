package dev.reader;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

final class FileCatalog {
	record Metadata(
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String category,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String mediaType,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") long size,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "^[0-9a-f]{64}$") String sha256,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) UUID sourceId,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) UUID noteId,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String state) {}
	record Quota(long usedBytes, long limitBytes) {}
	record Entry(Metadata file, String stage, String target, Instant expiry, Instant lease) {}
	private static final RowMapper<Entry> ROW = (r, i) -> new Entry(new Metadata(r.getObject("id", UUID.class),
			r.getString("category"), r.getString("media_type"), r.getLong("byte_size"), r.getString("sha256"),
			r.getObject("source_id", UUID.class), r.getObject("note_id", UUID.class), r.getString("state")), r.getString("stage_key"), r.getString("final_key"),
			r.getTimestamp("expires_at").toInstant(), r.getTimestamp("lease_until").toInstant());
	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final long limit;

	FileCatalog(JdbcTemplate jdbc, TransactionTemplate tx, long limit) {
		this.jdbc = jdbc;
		this.tx = tx;
		this.limit = limit;
		if (limit <= 0) throw new IllegalArgumentException("Invalid file quota");
	}
	static final class Conflict extends ResponseStatusException {
		private static final long serialVersionUID = 1L;
		Conflict() { super(HttpStatus.CONFLICT); }
	}
	static ResponseStatusException error(HttpStatus status) {
		return status == HttpStatus.CONFLICT ? new Conflict() : new ResponseStatusException(status);
	}
	private boolean lock(UUID owner) {
		return !jdbc.queryForList("SELECT id FROM reader_users WHERE id=? FOR UPDATE", UUID.class, owner).isEmpty();
	}
	Quota quota(UUID owner) {
		return new Quota(Objects.requireNonNull(jdbc.queryForObject("SELECT COALESCE(SUM(byte_size),0) FROM reader_files WHERE owner_id=?", Long.class, owner)), limit);
	}
	Entry get(UUID owner, UUID id) {
		return jdbc.query("SELECT * FROM reader_files WHERE owner_id=? AND id=?", ROW, owner, id)
				.stream().findFirst().orElseThrow(() -> error(HttpStatus.NOT_FOUND));
	}
	List<Metadata> list(UUID owner, UUID noteId) {
		if (noteId == null) {
			return jdbc.query("SELECT * FROM reader_files WHERE owner_id=? ORDER BY id", ROW, owner).stream().map(Entry::file).toList();
		}
		if (jdbc.queryForList("SELECT id FROM notes WHERE id=? AND owner_user_id=?", UUID.class, noteId, owner).isEmpty()) {
			throw error(HttpStatus.NOT_FOUND);
		}
		return jdbc.query("SELECT * FROM reader_files WHERE owner_id=? AND note_id=? ORDER BY id", ROW, owner, noteId).stream().map(Entry::file).toList();
	}
	Entry reserve(UUID owner, Metadata m, String stage, Instant expiry, Instant lease) {
		return tx.execute(s -> {
			if (!lock(owner)) throw error(HttpStatus.NOT_FOUND);
			if (m.noteId() != null && jdbc.queryForList("SELECT id FROM notes WHERE id=? AND owner_user_id=? AND deleted_at IS NULL FOR UPDATE", UUID.class, m.noteId(), owner).isEmpty()) {
				throw error(HttpStatus.NOT_FOUND);
			}
			if (m.sourceId() != null) {
				UUID sourceNoteId = get(owner, m.sourceId()).file().noteId();
				if (m.noteId() != null && sourceNoteId != null && !m.noteId().equals(sourceNoteId)) throw error(HttpStatus.CONFLICT);
			}
			if (m.size() > limit - quota(owner).usedBytes()) throw error(HttpStatus.CONFLICT);
			String target = "reader/files/final/" + m.id();
			jdbc.update("INSERT INTO reader_files(id,owner_id,category,media_type,byte_size,sha256,source_id,note_id,state,stage_key,final_key,expires_at,lease_until) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
					m.id(), owner, m.category(), m.mediaType(), m.size(), m.sha256(), m.sourceId(), m.noteId(), m.state(), stage, target,
					Timestamp.from(expiry), Timestamp.from(lease));
			return get(owner, m.id());
		});
	}
	Entry claim(UUID owner, UUID id, long leaseSeconds) {
		return tx.execute(s -> {
			lock(owner);
			var row = get(owner, id);
			if (!row.file().state().equals("PENDING") || !row.expiry().isAfter(Instant.now())) throw error(HttpStatus.CONFLICT);
			jdbc.update("UPDATE reader_files SET state='FINALIZING',lease_until=? WHERE id=?", Timestamp.from(Instant.now().plusSeconds(leaseSeconds)), id);
			return get(owner, id);
		});
	}
	Metadata ready(UUID owner, UUID id) {
		return tx.execute(s -> {
			lock(owner);
			var row = get(owner, id);
			if (!row.file().state().equals("FINALIZING") || !row.lease().isAfter(Instant.now())) throw error(HttpStatus.CONFLICT);
			queueStage(jdbc, row);
			jdbc.update("UPDATE reader_files SET state='READY',stage_key=NULL WHERE id=?", id);
			return get(owner, id).file();
		});
	}
	private static void queueStage(JdbcTemplate jdbc, Entry row) {
		if (row.stage() != null) queue(jdbc, row.stage(), row.expiry().plusSeconds(300));
	}
	private static void queue(JdbcTemplate jdbc, String key, Instant after) {
		jdbc.update("INSERT INTO file_deletions(object_key,delete_after) VALUES(?,?)", key, Timestamp.from(after));
	}
	private static void retire(JdbcTemplate jdbc, Entry row) {
		queueStage(jdbc, row);
		if (row.file().state().equals("FINALIZING")) queue(jdbc, row.target(), row.lease().plusSeconds(300));
		else jdbc.update("INSERT INTO file_deletions(object_key,delete_after) VALUES(?,CURRENT_TIMESTAMP)", row.target());
		jdbc.update("DELETE FROM reader_files WHERE id=?", row.file().id());
	}
	// Caller holds the owner lock even when the S3 integration is disabled.
	static void retireNote(JdbcTemplate jdbc, UUID owner, UUID noteId) {
		jdbc.query("SELECT * FROM reader_files WHERE owner_id=? AND note_id=?", ROW, owner, noteId).forEach(row -> retire(jdbc, row));
	}
	static void retireAccount(JdbcTemplate jdbc, UUID owner) {
		jdbc.query("SELECT * FROM reader_files WHERE owner_id=?", ROW, owner).forEach(row -> retire(jdbc, row));
	}
	void abort(UUID owner, UUID id) {
		tx.executeWithoutResult(s -> {
			lock(owner);
			jdbc.query("SELECT * FROM reader_files WHERE owner_id=? AND id=? AND state='FINALIZING'", ROW, owner, id)
					.forEach(row -> retire(jdbc, row));
		});
	}
	void remove(UUID owner, UUID id) {
		tx.executeWithoutResult(s -> { lock(owner); retire(jdbc, get(owner, id)); });
	}
	void expire() {
		var rows = jdbc.query("SELECT owner_id,id FROM reader_files WHERE state<>'READY' AND lease_until<=CURRENT_TIMESTAMP",
				(r, n) -> List.of(r.getObject(1, UUID.class), r.getObject(2, UUID.class)));
		for (var ids : rows) tx.executeWithoutResult(s -> {
			lock(ids.getFirst());
			jdbc.query("SELECT * FROM reader_files WHERE id=? AND state<>'READY' AND lease_until<=CURRENT_TIMESTAMP", ROW, ids.getLast())
					.forEach(row -> retire(jdbc, row));
		});
	}
	List<String> due() {
		return jdbc.queryForList("SELECT object_key FROM file_deletions WHERE delete_after<=CURRENT_TIMESTAMP", String.class);
	}
	void acknowledge(String key) { jdbc.update("DELETE FROM file_deletions WHERE object_key=?", key); }
	boolean unreferenced(String key) {
		return Long.valueOf(0).equals(jdbc.queryForObject("""
				SELECT COUNT(*) FROM (
				    SELECT id FROM reader_files WHERE stage_key=? OR final_key=?
				    UNION ALL SELECT NULL FROM file_deletions WHERE object_key=? AND delete_after>CURRENT_TIMESTAMP
				) refs
				""", Long.class, key, key, key));
	}
}
