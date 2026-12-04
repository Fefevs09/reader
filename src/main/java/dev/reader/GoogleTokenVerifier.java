package dev.reader;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

@Component
@Profile("!legacy")
final class GoogleTokenVerifier {
	record Identity(String subject, String email, boolean verified, String hostedDomain, String nonce) {}
	static final class Unavailable extends RuntimeException {}
	private final JwtDecoder decoder;
	private final String clientId;
	GoogleTokenVerifier(JwtDecoder decoder, @Value("${reader.google.client-id:}") String clientId) {
		this.decoder = decoder; this.clientId = clientId;
	}
	boolean configured() { return !clientId.isBlank(); }
	Identity verify(String raw) {
		if (!configured()) throw new Unavailable();
		if (raw == null || raw.length() > 16384) return null;
		Jwt jwt;
		try { jwt = decoder.decode(raw); }
		catch (BadJwtException ex) { return null; }
		catch (JwtException ex) { throw new Unavailable(); }
		try { return validateClaims(jwt); }
		catch (IllegalArgumentException | ClassCastException ex) { return null; }
	}
	private Identity validateClaims(Jwt jwt) {
		String issuer = jwt.getClaimAsString("iss");
		List<String> audience = jwt.getAudience();
		String azp = jwt.getClaimAsString("azp");
		String subject = jwt.getSubject();
		String nonce = jwt.getClaimAsString("nonce");
		if (!("accounts.google.com".equals(issuer) || "https://accounts.google.com".equals(issuer))
				|| jwt.getExpiresAt() == null || !Instant.now().isBefore(jwt.getExpiresAt())
				|| audience == null || !audience.contains(clientId) || (audience.size() > 1 && !clientId.equals(azp))
				|| (azp != null && !clientId.equals(azp)) || subject == null || !subject.matches("[\\x21-\\x7e]{1,255}")
				|| nonce == null || !nonce.matches("[A-Za-z0-9_-]{43}")) return null;
		return new Identity(subject, EmailChallenges.normalizeEmail(jwt.getClaimAsString("email")),
				Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified")), jwt.getClaimAsString("hd"), nonce);
	}

	@Configuration(proxyBeanMethods = false)
	@Profile("!legacy")
	static class DecoderConfiguration {
		@Bean
		JwtDecoder googleJwtDecoder() {
			var factory = new SimpleClientHttpRequestFactory();
			factory.setConnectTimeout(Duration.ofSeconds(3));
			factory.setReadTimeout(Duration.ofSeconds(3));
			return NimbusJwtDecoder.withJwkSetUri("https://www.googleapis.com/oauth2/v3/certs")
					.restOperations(new RestTemplate(factory)).build();
		}
	}
}
