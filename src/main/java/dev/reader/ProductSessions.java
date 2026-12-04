package dev.reader;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("!legacy")
final class ProductSessions {
	record Tokens(String tokenType, String accessToken, long expiresIn, String refreshToken) {}
	private record Session(UUID id, UUID userId, Instant idleExpiry, Instant absoluteExpiry, boolean revoked) {}
	private record User(UUID id, String hash, boolean verified) {}
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final SecureRandom random = new SecureRandom();
	private final Pbkdf2PasswordEncoder encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
	private final String dummyHash = encoder.encode("reader-dummy-password-for-unknown-users");
	private final long accessSeconds;
	private final long idleSeconds;
	private final long absoluteSeconds;

	ProductSessions(JdbcTemplate jdbc, TransactionTemplate transactions,
			@Value("${reader.session.access-seconds:600}") long accessSeconds,
			@Value("${reader.session.idle-seconds:2592000}") long idleSeconds,
			@Value("${reader.session.absolute-seconds:7776000}") long absoluteSeconds) {
		if (accessSeconds < 1 || idleSeconds < 1 || absoluteSeconds < 1) throw new IllegalArgumentException("Invalid session lifetime");
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.accessSeconds = accessSeconds;
		this.idleSeconds = idleSeconds;
		this.absoluteSeconds = absoluteSeconds;
	}

	Tokens login(String email, String password) {
		if (email == null || password == null || email.length() > 320 || password.getBytes(StandardCharsets.UTF_8).length > 1024) return null;
		String normalized = email.trim().toLowerCase(Locale.ROOT);
		List<User> users = jdbc.query("SELECT id, password_hash, email_verified FROM reader_users WHERE email=?",
				(rs, row) -> new User(rs.getObject("id", UUID.class), rs.getString("password_hash"), rs.getBoolean("email_verified")), normalized);
		User user = users.isEmpty() ? null : users.getFirst();
		String hash = user == null || user.hash() == null ? dummyHash : user.hash();
		boolean matches;
		try { matches = encoder.matches(password, hash); } catch (IllegalArgumentException ex) { matches = false; }
		if (!matches || user == null || user.hash() == null || !user.verified()) return null;
		return transactions.execute(status -> {
			List<User> locked = jdbc.query("SELECT id,password_hash,email_verified FROM reader_users WHERE id=? FOR UPDATE",
					(rs, row) -> new User(rs.getObject("id", UUID.class), rs.getString("password_hash"), rs.getBoolean("email_verified")), user.id());
			if (locked.isEmpty() || !locked.getFirst().verified() || !hash.equals(locked.getFirst().hash())) return null;
			return issue(user.id());
		});
	}

	Tokens issue(UUID userId) {
		Instant now = Instant.now();
		String access = token();
		String refresh = token();
		Instant idle = now.plusSeconds(Math.min(idleSeconds, absoluteSeconds));
		Instant expires = now.plusSeconds(Math.min(accessSeconds, Math.min(idleSeconds, absoluteSeconds)));
		jdbc.update("INSERT INTO auth_sessions (id,user_id,access_hash,refresh_hash,authenticated_at,access_expires_at,idle_expires_at,absolute_expires_at) VALUES (?,?,?,?,?,?,?,?)",
				UUID.randomUUID(), userId, digest(access), digest(refresh), ts(now), ts(expires), ts(idle), ts(now.plusSeconds(absoluteSeconds)));
		return new Tokens("Bearer", access, expires.getEpochSecond() - now.getEpochSecond(), refresh);
	}

	Tokens refresh(String refresh) {
		if (!validToken(refresh)) return null;
		String hash = digest(refresh);
		return transactions.execute(status -> {
			List<Session> rows = jdbc.query("SELECT id,user_id,idle_expires_at,absolute_expires_at,revoked_at FROM auth_sessions WHERE refresh_hash=? FOR UPDATE", this::session, hash);
			if (rows.isEmpty()) {
				List<UUID> used = jdbc.query("SELECT session_id FROM used_refresh_tokens WHERE token_hash=?", (rs, row) -> rs.getObject(1, UUID.class), hash);
				if (!used.isEmpty()) jdbc.update("UPDATE auth_sessions SET revoked_at=? WHERE id=? AND revoked_at IS NULL", ts(Instant.now()), used.getFirst());
				return null;
			}
			Session s = rows.getFirst();
			Instant now = Instant.now();
			if (s.revoked() || !now.isBefore(s.idleExpiry()) || !now.isBefore(s.absoluteExpiry())) return null;
			String access = token();
			String replacement = token();
			jdbc.update("INSERT INTO used_refresh_tokens (token_hash,session_id,used_at) VALUES (?,?,?)", hash, s.id(), ts(now));
			Instant idle = now.plusSeconds(idleSeconds).isBefore(s.absoluteExpiry()) ? now.plusSeconds(idleSeconds) : s.absoluteExpiry();
			Instant expires = now.plusSeconds(accessSeconds).isBefore(idle) ? now.plusSeconds(accessSeconds) : idle;
			jdbc.update("UPDATE auth_sessions SET access_hash=?,refresh_hash=?,access_expires_at=?,idle_expires_at=? WHERE id=?", digest(access), digest(replacement), ts(expires), ts(idle), s.id());
			return new Tokens("Bearer", access, Math.max(0, expires.getEpochSecond() - now.getEpochSecond()), replacement);
		});
	}

	ProductPrincipal authenticate(String token) {
		if (!validToken(token)) return null;
		Instant now = Instant.now();
		List<ProductPrincipal> rows = jdbc.query("SELECT id,user_id FROM auth_sessions WHERE access_hash=? AND revoked_at IS NULL AND access_expires_at>? AND idle_expires_at>? AND absolute_expires_at>?",
				(rs, row) -> new ProductPrincipal(rs.getObject("user_id", UUID.class), rs.getObject("id", UUID.class)), digest(token), ts(now), ts(now), ts(now));
		return rows.isEmpty() ? null : rows.getFirst();
	}

	void logout(ProductPrincipal principal) {
		jdbc.update("UPDATE auth_sessions SET revoked_at=? WHERE id=? AND user_id=? AND revoked_at IS NULL", ts(Instant.now()), principal.sessionId(), principal.userId());
	}

	private Session session(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
		return new Session(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getTimestamp("idle_expires_at").toInstant(),
				rs.getTimestamp("absolute_expires_at").toInstant(), rs.getTimestamp("revoked_at") != null);
	}
	private String token() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
	private static boolean validToken(String token) { return token != null && token.matches("[A-Za-z0-9_-]{43}"); }
	private static Timestamp ts(Instant instant) { return Timestamp.from(instant); }
	private static String digest(String token) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII))); }
		catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
	}
}
