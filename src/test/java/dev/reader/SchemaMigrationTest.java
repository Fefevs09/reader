package dev.reader;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class SchemaMigrationTest {
	@Test
	void existingNotesSurviveAndOwnershipConstraintsHoldOnH2() {
		SchemaMigrationAssertions.verify("jdbc:h2:mem:migration_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
	}
}
