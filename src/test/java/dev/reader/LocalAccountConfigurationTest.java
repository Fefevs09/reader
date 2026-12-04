package dev.reader;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class LocalAccountConfigurationTest {
	@Test
	void rejectsUsernameContainingPostgresUnsupportedNullCharacter() {
		var configuration = new LocalSecurityConfiguration();
		assertThrows(IllegalArgumentException.class,
				() -> configuration.localAccount("invalid\u0000name", "synthetic-password", new BCryptPasswordEncoder()));
	}
}
