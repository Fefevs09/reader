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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("!legacy")
final class EmailChallenges {
	private record User(UUID id, boolean verified, String hash) {}
	private record Challenge(UUID id, UUID userId, Instant expires, boolean consumed) {}
	private record Delivery(String email, String purpose, String token) {}
	private static final Logger LOG = LoggerFactory.getLogger(EmailChallenges.class);
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;
	private final ChallengeDelivery delivery;
	private final SecureRandom random = new SecureRandom();
	private final ThreadPoolExecutor mailExecutor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
			new ArrayBlockingQueue<>(100), task -> { Thread thread = new Thread(task, "reader-mail"); thread.setDaemon(true); return thread; });
	private final Pbkdf2PasswordEncoder encoder = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
	EmailChallenges(JdbcTemplate jdbc, TransactionTemplate transactions, ChallengeDelivery delivery) {
		this.jdbc = jdbc; this.transactions = transactions; this.delivery = delivery;
	}

	static String normalizeEmail(String email) {
		if (email == null || email.length() > 320) return null;
		String value = email.trim().toLowerCase(Locale.ROOT);
		if (!value.matches("[a-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?")) return null;
		if (value.contains("..")) return null;
		return value;
	}

	void request(String email, String purpose, boolean create) {
		Delivery result;
		try {
			result = transactions.execute(status -> {
				List<User> users = jdbc.query("SELECT id,email_verified,password_hash FROM reader_users WHERE email=? FOR UPDATE", this::user, email);
				User user;
				if (users.isEmpty()) {
					if (!create) return null;
					user = new User(UUID.randomUUID(), false, null);
					jdbc.update("INSERT INTO reader_users(id,email,email_verified) VALUES(?,?,?)", user.id(), email, false);
				} else user = users.getFirst();
				if ("EMAIL_VERIFICATION".equals(purpose) && user.verified()) return null;
				if ("PASSWORD_RESET".equals(purpose) && (!user.verified() || user.hash() == null)) return null;
				byte[] bytes = new byte[32]; random.nextBytes(bytes);
				String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
				Instant expires = Instant.now().plusSeconds("PASSWORD_RESET".equals(purpose) ? 1800 : 86400);
				jdbc.update("INSERT INTO auth_challenges(id,user_id,purpose,token_hash,expires_at) VALUES(?,?,?,?,?)", UUID.randomUUID(), user.id(), purpose, digest(token), Timestamp.from(expires));
				return new Delivery(email, purpose, token);
			});
		} catch (DuplicateKeyException ex) { return; }
		if (result != null) enqueue(result.email(), result.purpose(), result.token());
	}

	void enqueue(String email, String purpose, String token) {
		Delivery result = new Delivery(email, purpose, token);
			try {
				mailExecutor.execute(() -> {
					try { delivery.send(result.email(), result.purpose(), result.token()); }
					catch (RuntimeException ex) { logFailure(ex); }
				});
			} catch (RejectedExecutionException ex) { logFailure(ex); }
	}

	@PreDestroy
	void stop() { mailExecutor.shutdownNow(); }
	private static void logFailure(RuntimeException ex) {
		LOG.atWarn().addKeyValue("event", "email.delivery.failed").addKeyValue("exception.class", ex.getClass().getName()).log("Email delivery failed");
	}

	boolean confirm(String token, String password, String purpose) {
		if (token == null || !token.matches("[A-Za-z0-9_-]{43}") || !validPassword(password)) return false;
		String hash = digest(token);
		List<Challenge> matches = jdbc.query("SELECT id,user_id,expires_at,consumed_at FROM auth_challenges WHERE token_hash=? AND purpose=?", this::challenge, hash, purpose);
		if (matches.isEmpty()) return false;
		Challenge initial = matches.getFirst();
		if (initial.userId() == null || initial.consumed() || !Instant.now().isBefore(initial.expires())) return false;
		String passwordHash = encoder.encode(password);
		Boolean success = transactions.execute(status -> {
			List<User> users = jdbc.query("SELECT id,email_verified,password_hash FROM reader_users WHERE id=? FOR UPDATE", this::user, initial.userId());
			if (users.isEmpty()) return false;
			User user = users.getFirst();
			List<Challenge> locked = jdbc.query("SELECT id,user_id,expires_at,consumed_at FROM auth_challenges WHERE id=? AND purpose=? FOR UPDATE", this::challenge, initial.id(), purpose);
			Instant now = Instant.now();
			if (locked.isEmpty() || locked.getFirst().consumed() || !now.isBefore(locked.getFirst().expires())) return false;
			if ("EMAIL_VERIFICATION".equals(purpose) && user.verified()) return false;
			if ("PASSWORD_RESET".equals(purpose) && (!user.verified() || user.hash() == null)) return false;
			jdbc.update("UPDATE reader_users SET password_hash=?,email_verified=? WHERE id=?", passwordHash, true, user.id());
			jdbc.update("UPDATE auth_challenges SET consumed_at=? WHERE user_id=? AND purpose=? AND consumed_at IS NULL", Timestamp.from(now), user.id(), purpose);
			if ("PASSWORD_RESET".equals(purpose)) jdbc.update("UPDATE auth_sessions SET revoked_at=? WHERE user_id=? AND revoked_at IS NULL", Timestamp.from(now), user.id());
			return true;
		});
		return Boolean.TRUE.equals(success);
	}

	private User user(java.sql.ResultSet rs, int n) throws java.sql.SQLException { return new User(rs.getObject("id", UUID.class), rs.getBoolean("email_verified"), rs.getString("password_hash")); }
	private Challenge challenge(java.sql.ResultSet rs, int n) throws java.sql.SQLException { return new Challenge(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getTimestamp("expires_at").toInstant(), rs.getTimestamp("consumed_at") != null); }
	private static boolean validPassword(String password) {
		if (password == null || password.isBlank() || password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > 1024 || password.indexOf('\0') >= 0) return false;
		for (int i = 0; i < password.length(); i++) {
			char c = password.charAt(i);
			if (Character.isHighSurrogate(c)) { if (++i == password.length() || !Character.isLowSurrogate(password.charAt(i))) return false; }
			else if (Character.isLowSurrogate(c)) return false;
		}
		return true;
	}
	static String digest(String token) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII))); }
		catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
	}
}
