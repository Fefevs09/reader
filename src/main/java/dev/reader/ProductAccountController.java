package dev.reader;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@Profile("!legacy")
@RequestMapping("/api/me")
@SecurityRequirement(name = "bearerAuth")
final class ProductAccountController {
	record ProfileView(UUID id, String email, boolean emailVerified, String displayName, boolean noStressMode) {}
	record SessionView(UUID id, Instant authenticatedAt, Instant idleExpiresAt, Instant absoluteExpiresAt, boolean current) {}
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final long recentSeconds;

	ProductAccountController(JdbcTemplate jdbc, TransactionTemplate transactions, @Value("${reader.auth.recent-seconds:600}") long recentSeconds) {
		if (recentSeconds < 1) throw new IllegalArgumentException("Invalid recent authentication interval");
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.recentSeconds = recentSeconds;
	}

	@GetMapping
	ProfileView profile(Authentication auth) {
		var user = principal(auth);
		List<ProfileView> rows = jdbc.query("SELECT id,email,email_verified,display_name,no_stress_mode FROM reader_users WHERE id=?",
				(rs, n) -> new ProfileView(rs.getObject("id", UUID.class), rs.getString("email"), rs.getBoolean("email_verified"), rs.getString("display_name"), rs.getBoolean("no_stress_mode")), user.userId());
		return rows.stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
	}

	@PatchMapping(consumes = "application/json")
	ProfileView update(Authentication auth, @RequestBody JsonNode body) {
		if (!body.isObject() || body.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		boolean hasName = body.has("displayName");
		boolean hasMode = body.has("noStressMode");
		if ((!hasName && !hasMode) || body.size() != (hasName ? 1 : 0) + (hasMode ? 1 : 0)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		String name = null;
		if (hasName) {
			JsonNode field = body.get("displayName");
			if (!field.isNull() && !field.isTextual()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
			name = field.isNull() ? null : field.textValue();
			if (name != null && !validName(name)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
		}
		Boolean mode = null;
		if (hasMode) {
			JsonNode field = body.get("noStressMode");
			if (!field.isBoolean()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
			mode = field.booleanValue();
		}
		UUID userId = principal(auth).userId();
		int updated = hasName && hasMode
				? jdbc.update("UPDATE reader_users SET display_name=?, no_stress_mode=? WHERE id=?", name, mode, userId)
				: hasName ? jdbc.update("UPDATE reader_users SET display_name=? WHERE id=?", name, userId)
				: jdbc.update("UPDATE reader_users SET no_stress_mode=? WHERE id=?", mode, userId);
		if (updated == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		return profile(auth);
	}

	@GetMapping("/sessions")
	List<SessionView> sessions(Authentication auth) {
		ProductPrincipal principal = principal(auth);
		return jdbc.query("SELECT id,authenticated_at,idle_expires_at,absolute_expires_at FROM auth_sessions WHERE user_id=? AND revoked_at IS NULL ORDER BY authenticated_at",
				(rs, n) -> new SessionView(rs.getObject("id", UUID.class), rs.getTimestamp("authenticated_at").toInstant(),
						rs.getTimestamp("idle_expires_at").toInstant(), rs.getTimestamp("absolute_expires_at").toInstant(),
						principal.sessionId().equals(rs.getObject("id", UUID.class))), principal.userId());
	}

	@DeleteMapping("/sessions/{id}")
	ResponseEntity<Void> revoke(Authentication auth, @PathVariable String id) {
		UUID session;
		try { session = NoteRequestValidation.id(id); } catch (IllegalArgumentException ex) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
		if (jdbc.update("UPDATE auth_sessions SET revoked_at=COALESCE(revoked_at,?) WHERE id=? AND user_id=?", Timestamp.from(Instant.now()), session, principal(auth).userId()) == 0) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		}
		return ResponseEntity.noContent().build();
	}

	@DeleteMapping
	ResponseEntity<Void> delete(Authentication auth) {
		ProductPrincipal principal = principal(auth);
		Boolean removed = transactions.execute(status -> {
			Instant now = Instant.now();
			jdbc.queryForObject("SELECT id FROM google_identity_lock WHERE id=1 FOR UPDATE", Integer.class);
			List<UUID> users = jdbc.query("SELECT id FROM reader_users WHERE id=? FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), principal.userId());
			if (users.isEmpty()) return false;
			List<Instant> rows = jdbc.query("SELECT authenticated_at FROM auth_sessions WHERE id=? AND user_id=? AND revoked_at IS NULL AND access_expires_at>? AND idle_expires_at>? AND absolute_expires_at>? FOR UPDATE",
					(rs, n) -> rs.getTimestamp(1).toInstant(), principal.sessionId(), principal.userId(), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
			if (rows.isEmpty() || rows.getFirst().isBefore(now.minusSeconds(recentSeconds))) return false;
			jdbc.update("UPDATE auth_challenges SET consumed_at=COALESCE(consumed_at,?),pending_subject=NULL,pending_email=NULL WHERE purpose=? AND (pending_email=(SELECT email FROM reader_users WHERE id=?) OR pending_subject IN (SELECT subject FROM external_identities WHERE user_id=? AND provider=?))",
					Timestamp.from(now), "GOOGLE_EMAIL_CONFIRMATION", principal.userId(), principal.userId(), "google");
			FileCatalog.retireAccount(jdbc, principal.userId());
			return jdbc.update("DELETE FROM reader_users WHERE id=?", principal.userId()) == 1;
		});
		if (!Boolean.TRUE.equals(removed)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
		return ResponseEntity.noContent().build();
	}

	private ProductPrincipal principal(Authentication auth) { return (ProductPrincipal) auth.getPrincipal(); }
	private boolean validName(String name) {
		if (name.length() > 200 || name.indexOf('\0') >= 0) return false;
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (++i == name.length() || !Character.isLowSurrogate(name.charAt(i))) return false;
			} else if (Character.isLowSurrogate(c)) return false;
		}
		return true;
	}
}
