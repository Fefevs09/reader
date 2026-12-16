package dev.reader;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

final class DeleteConfirmation {
	private DeleteConfirmation() {}

	static void require(JdbcTemplate jdbc, UUID owner, UUID target, String confirmation) {
		var modes = jdbc.query("SELECT no_stress_mode FROM reader_users WHERE id=?", (rs, n) -> rs.getBoolean(1), owner);
		if (modes.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		if (confirmation == null) {
			if (Boolean.TRUE.equals(modes.getFirst())) throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED);
		} else if (!target.toString().equalsIgnoreCase(confirmation)) {
			throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED);
		}
	}
}
