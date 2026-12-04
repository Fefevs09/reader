package dev.reader;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("!legacy")
final class GoogleSignIn {
	record Result(int status, ProductSessions.Tokens tokens, String email, String confirmation) {}
	private record Pending(UUID id, String email, String subject, Instant expires, boolean consumed) {}
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ProductSessions sessions;
	private final EmailChallenges email;
	private final SecureRandom random = new SecureRandom();
	GoogleSignIn(JdbcTemplate jdbc, TransactionTemplate transactions, ProductSessions sessions, EmailChallenges email) {
		this.jdbc = jdbc; this.transactions = transactions; this.sessions = sessions; this.email = email;
	}
	String nonce() {
		String token = token();
		jdbc.update("INSERT INTO auth_challenges(id,purpose,token_hash,expires_at) VALUES(?,?,?,?)", UUID.randomUUID(), "GOOGLE_NONCE", EmailChallenges.digest(token), Timestamp.from(Instant.now().plusSeconds(300)));
		return token;
	}
	Result signIn(GoogleTokenVerifier.Identity identity) {
		try {
			boolean observedIdentity = !jdbc.query("SELECT user_id FROM external_identities WHERE provider=? AND subject=?",
					(rs, n) -> rs.getObject(1, UUID.class), "google", identity.subject()).isEmpty();
			boolean observedPending = hasPending(identity.subject(), identity.email());
			Result result = transactions.execute(status -> {
				lockIdentities();
				Instant now = Instant.now();
				int consumed = jdbc.update("UPDATE auth_challenges SET consumed_at=? WHERE purpose=? AND token_hash=? AND consumed_at IS NULL AND expires_at>?",
						Timestamp.from(now), "GOOGLE_NONCE", EmailChallenges.digest(identity.nonce()), Timestamp.from(now));
				if (consumed != 1) return new Result(401, null, null, null);
				if (observedIdentity && jdbc.query("SELECT user_id FROM external_identities WHERE provider=? AND subject=?",
						(rs, n) -> rs.getObject(1, UUID.class), "google", identity.subject()).isEmpty()) return new Result(401, null, null, null);
				if (observedPending && jdbc.query("SELECT user_id FROM external_identities WHERE provider=? AND subject=?",
						(rs, n) -> rs.getObject(1, UUID.class), "google", identity.subject()).isEmpty()
						&& !hasPending(identity.subject(), identity.email())) return new Result(401, null, null, null);
				return resolve(identity);
			});
			if (result != null && result.status() == 202) email.enqueue(result.email(), "GOOGLE_EMAIL_CONFIRMATION", result.confirmation());
			return result;
		} catch (DuplicateKeyException ex) { return new Result(409, null, null, null); }
	}
	private Result resolve(GoogleTokenVerifier.Identity identity) {
		List<UUID> owners = jdbc.query("SELECT user_id FROM external_identities WHERE provider=? AND subject=?", (rs, n) -> rs.getObject(1, UUID.class), "google", identity.subject());
		if (!owners.isEmpty()) {
			List<UUID> users = jdbc.query("SELECT id FROM reader_users WHERE id=? AND email_verified=? FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), owners.getFirst(), true);
			if (users.isEmpty()) return new Result(401, null, null, null);
			String storedEmail = jdbc.queryForObject("SELECT email FROM reader_users WHERE id=?", String.class, users.getFirst());
			clearPending(identity.subject(), storedEmail);
			return new Result(200, sessions.issue(users.getFirst()), null, null);
		}
		String address = identity.email();
		if (address == null) return new Result(400, null, null, null);
		if (!jdbc.query("SELECT id FROM reader_users WHERE email=?", (rs, n) -> rs.getObject(1, UUID.class), address).isEmpty()) return new Result(409, null, null, null);
		boolean authoritative = identity.verified() && (address.endsWith("@gmail.com") || (identity.hostedDomain() != null && !identity.hostedDomain().isBlank()));
		if (!authoritative) {
			String token = token();
			jdbc.update("INSERT INTO auth_challenges(id,purpose,token_hash,expires_at,pending_email,pending_subject) VALUES(?,?,?,?,?,?)",
					UUID.randomUUID(), "GOOGLE_EMAIL_CONFIRMATION", EmailChallenges.digest(token), Timestamp.from(Instant.now().plusSeconds(86400)), address, identity.subject());
			return new Result(202, null, address, token);
		}
		return create(address, identity.subject());
	}
	Result confirm(String token) {
		if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return new Result(400, null, null, null);
		try {
			return transactions.execute(status -> {
				lockIdentities();
				List<Pending> rows = jdbc.query("SELECT id,pending_email,pending_subject,expires_at,consumed_at FROM auth_challenges WHERE purpose=? AND token_hash=? FOR UPDATE",
						(rs, n) -> new Pending(rs.getObject("id", UUID.class), rs.getString("pending_email"), rs.getString("pending_subject"), rs.getTimestamp("expires_at").toInstant(), rs.getTimestamp("consumed_at") != null), "GOOGLE_EMAIL_CONFIRMATION", EmailChallenges.digest(token));
				if (rows.isEmpty()) return new Result(400, null, null, null);
				Pending pending = rows.getFirst();
				if (pending.consumed() || pending.email() == null || pending.subject() == null || !Instant.now().isBefore(pending.expires())) return new Result(400, null, null, null);
				jdbc.update("UPDATE auth_challenges SET consumed_at=? WHERE id=?", Timestamp.from(Instant.now()), pending.id());
				if (!jdbc.query("SELECT id FROM reader_users WHERE email=?", (rs, n) -> rs.getObject(1, UUID.class), pending.email()).isEmpty()
						|| !jdbc.query("SELECT id FROM external_identities WHERE provider=? AND subject=?", (rs, n) -> rs.getObject(1, UUID.class), "google", pending.subject()).isEmpty()) return new Result(409, null, null, null);
				Result created = create(pending.email(), pending.subject());
				return created;
			});
		} catch (DuplicateKeyException ex) { return new Result(409, null, null, null); }
	}
	private Result create(String address, String subject) {
		UUID user = UUID.randomUUID();
		jdbc.update("INSERT INTO reader_users(id,email,email_verified) VALUES(?,?,?)", user, address, true);
		jdbc.update("INSERT INTO external_identities(id,user_id,provider,subject) VALUES(?,?,?,?)", UUID.randomUUID(), user, "google", subject);
		clearPending(subject, address);
		return new Result(200, sessions.issue(user), null, null);
	}
	private void lockIdentities() { jdbc.queryForObject("SELECT id FROM google_identity_lock WHERE id=1 FOR UPDATE", Integer.class); }
	private boolean hasPending(String subject, String address) {
		return !jdbc.query("SELECT id FROM auth_challenges WHERE purpose=? AND consumed_at IS NULL AND expires_at>? AND (pending_subject=? OR pending_email=?)",
				(rs, n) -> rs.getObject(1, UUID.class), "GOOGLE_EMAIL_CONFIRMATION", Timestamp.from(Instant.now()), subject, address).isEmpty();
	}
	private void clearPending(String subject, String address) {
		jdbc.update("UPDATE auth_challenges SET consumed_at=COALESCE(consumed_at,?),pending_subject=NULL,pending_email=NULL WHERE purpose=? AND (pending_subject=? OR pending_email=?)",
				Timestamp.from(Instant.now()), "GOOGLE_EMAIL_CONFIRMATION", subject, address);
	}
	private String token() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
}
