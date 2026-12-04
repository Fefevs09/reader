package dev.reader;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class FoldersIntegrationTest {
	@Test
	void parentValidationAndPageShareOneDatabaseSnapshot() {
		org.h2.jdbcx.JdbcDataSource dataSource = new org.h2.jdbcx.JdbcDataSource();
		dataSource.setURL("jdbc:h2:mem:folder-snapshot-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
		FolderSnapshotAssertions.verify(dataSource);
	}

	@Test
	void folderTreeIsScopedToAnAccountAndRejectsInvalidChanges() throws Exception {
		try (var app = new SpringApplicationBuilder(ReaderApplication.class).initializers(context ->
				context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("folders-test", Map.of(
						"server.port", "0", "spring.datasource.url", "jdbc:h2:mem:folder-flow")))).run()) {
			int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			FolderFlowAssertions.verify(port, app.getBean(JdbcTemplate.class), app.getBean(ProductSessions.class));
		}
	}
}
