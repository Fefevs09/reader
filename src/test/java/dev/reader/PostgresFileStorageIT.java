package dev.reader;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

class PostgresFileStorageIT {
	@Test
	void postgresStorage() throws Exception {
		try (var db = new PostgreSQLContainer("postgres:18.7-bookworm")) {
			db.start();
			new FileStorageIntegrationTest().verify(Map.of("spring.datasource.url", db.getJdbcUrl(),
					"spring.datasource.username", db.getUsername(), "spring.datasource.password", db.getPassword()));
		}
	}
}
