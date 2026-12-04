package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.support.TransactionTemplate;

final class FolderSnapshotAssertions {
	private FolderSnapshotAssertions() {}

	static void verify(DataSource dataSource) {
		org.flywaydb.core.Flyway.configure().dataSource(dataSource).load().migrate();
		JdbcTemplate writer = new JdbcTemplate(dataSource);
		UUID owner = UUID.randomUUID(), parent = UUID.randomUUID(), child = UUID.randomUUID();
		writer.update("INSERT INTO reader_users(id,email) VALUES(?,?)", owner, "folder-snapshot-" + owner + "@example.test");
		writer.update("INSERT INTO folders(id,owner_user_id,name,sort_position) VALUES(?,?,?,?)", parent, owner, "Parent", 0);
		writer.update("INSERT INTO folders(id,owner_user_id,parent_id,name,sort_position) VALUES(?,?,?,?,?)", child, owner, parent, "Child", 0);

		JdbcTemplate observed = new JdbcTemplate(dataSource) {
			@Override
			public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
				List<T> result = super.query(sql, mapper, args);
				boolean separateParentLookup = sql.equals("SELECT id FROM folders WHERE owner_user_id=? AND id=?")
						|| sql.equals("SELECT id,name,parent_id,color,icon,sort_position FROM folders WHERE owner_user_id=? AND id=?");
				boolean combinedParentPage = sql.contains("LEFT JOIN") && sql.contains("parent.id=?");
				if (separateParentLookup || combinedParentPage) {
					TransactionTemplate concurrent = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
					concurrent.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
					concurrent.executeWithoutResult(status -> {
						writer.update("UPDATE folders SET parent_id=NULL,sort_position=1 WHERE id=?", child);
						writer.update("DELETE FROM folders WHERE id=?", parent);
						writer.update("UPDATE folders SET sort_position=0 WHERE id=?", child);
					});
				}
				return result;
			}
		};
		var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
		var controller = new FoldersController(observed, transactions, 30);
		var request = new MockHttpServletRequest();
		request.setQueryString("parentId=" + parent);
		var auth = UsernamePasswordAuthenticationToken.authenticated(new ProductPrincipal(owner, UUID.randomUUID()), null, List.of());
		FoldersController.FolderPageResponse page = controller.list(request, auth);
		assertEquals(List.of(child), page.items().stream().map(FoldersController.FolderResponse::id).toList());
		assertEquals(parent, page.items().getFirst().parentId());
		assertEquals(0, writer.queryForObject("SELECT COUNT(*) FROM folders WHERE id=?", Integer.class, parent));
		assertEquals(null, writer.queryForObject("SELECT parent_id FROM folders WHERE id=?", UUID.class, child));
	}
}
