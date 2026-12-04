package dev.reader;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!legacy")
final class AuthRateLimiter {
	private record Window(long start, int count) {}
	private final int limit;
	private final Map<String, Window> attempts = new HashMap<>();
	AuthRateLimiter(@Value("${reader.auth.attempts-per-minute:30}") int limit) {
		if (limit < 1) throw new IllegalArgumentException("Invalid attempt limit");
		this.limit = limit;
	}
	synchronized boolean allow(String address, String identity) {
		long now = System.currentTimeMillis();
		attempts.entrySet().removeIf(entry -> now - entry.getValue().start() >= 60000);
		String ip = "i:" + digest(address);
		String id = "u:" + digest(identity);
		if ((!attempts.containsKey(ip) || !attempts.containsKey(id)) && attempts.size() >= 9998) return false;
		Window a = attempts.getOrDefault(ip, new Window(now, 0));
		Window b = attempts.getOrDefault(id, new Window(now, 0));
		if (a.count() >= limit || b.count() >= limit) return false;
		attempts.put(ip, new Window(a.start(), a.count() + 1));
		attempts.put(id, new Window(b.start(), b.count() + 1));
		return true;
	}
	private static String digest(String value) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
		catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
	}
}
