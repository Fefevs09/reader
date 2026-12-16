package dev.reader;

import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Configuration(proxyBeanMethods = false)
@Profile("!legacy")
@EnableScheduling
final class TrashPurge {
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final AccountLockBoundary afterLock;
	private final int retentionDays;

	TrashPurge(JdbcTemplate jdbc, TransactionTemplate transactions, AccountLockBoundary afterLock,
			@Value("${reader.trash.retention-days:30}") int retentionDays,
			@Value("${reader.trash.purge-ms:3600000}") long purgeMs,
			@Value("${reader.trash.purge-initial-delay-ms:60000}") long initialDelayMs,
			@Value("${reader.trash.empty-token-seconds:300}") int emptyTokenSeconds) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.afterLock = afterLock;
		this.retentionDays = TrashStore.retentionDays(retentionDays);
		TrashStore.purgeInterval(purgeMs);
		TrashStore.purgeInitialDelay(initialDelayMs);
		TrashStore.emptyTokenSeconds(emptyTokenSeconds);
	}

	@Scheduled(initialDelayString = "${reader.trash.purge-initial-delay-ms:60000}", fixedDelayString = "${reader.trash.purge-ms:3600000}")
	void purge() {
		Timestamp cutoff = Timestamp.from(NotesController.now().minus(retentionDays, ChronoUnit.DAYS));
		List<Item> items = jdbc.query("SELECT owner_user_id, id, kind FROM ("
				+ "SELECT owner_user_id, id, deleted_at, 'NOTE' AS kind FROM notes WHERE deleted_at IS NOT NULL AND deleted_at<=? "
				+ "UNION ALL SELECT owner_user_id, id, deleted_at, 'FOLDER' FROM folders WHERE trash_root_id=id AND deleted_at<=?"
				+ ") expired ORDER BY deleted_at, id OFFSET 0 ROWS FETCH NEXT 500 ROWS ONLY",
				(rs, row) -> new Item(rs.getObject("owner_user_id", UUID.class), rs.getObject("id", UUID.class), rs.getString("kind")),
				cutoff, cutoff);
		for (Item item : items) {
			try {
				transactions.executeWithoutResult(status -> {
					NotesController.lockAccount(jdbc, item.owner(), afterLock);
					if ("NOTE".equals(item.kind())) TrashStore.deleteNote(jdbc, item.owner(), item.id());
					else TrashStore.deleteFolder(jdbc, item.owner(), item.id());
				});
			} catch (ResponseStatusException ex) {
				if (ex.getStatusCode().value() != 404) throw ex;
			}
		}
		transactions.executeWithoutResult(status -> jdbc.update("DELETE FROM trash_empty_tokens WHERE expires_at<=?", Timestamp.from(NotesController.now())));
	}

	private record Item(UUID owner, UUID id, String kind) {}
}
