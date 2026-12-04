package dev.reader;

import java.net.URI;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

@Component
@Profile("!legacy")
final class SmtpChallengeDelivery implements ChallengeDelivery {
	private final ObjectProvider<JavaMailSender> mail;
	private final boolean enabled;
	private final String from;
	private final String baseUrl;
	SmtpChallengeDelivery(ObjectProvider<JavaMailSender> mail, @Value("${reader.mail.enabled:false}") boolean enabled,
			@Value("${reader.mail.from:}") String from, @Value("${reader.mail.base-url:}") String baseUrl) {
		this.mail = mail; this.enabled = enabled; this.from = from; this.baseUrl = baseUrl;
	}
	@Override
	public void send(String email, String purpose, String token) {
		if (!enabled || from.isBlank() || baseUrl.isBlank()) throw new IllegalStateException("Email delivery is not configured");
		URI base = URI.create(baseUrl);
		if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
				|| base.getQuery() != null || base.getFragment() != null) throw new IllegalStateException("Invalid email link base");
		JavaMailSender sender = mail.getIfAvailable();
		if (sender == null) throw new IllegalStateException("Email delivery is not configured");
		var message = new SimpleMailMessage();
		message.setFrom(from);
		message.setTo(email);
		message.setSubject("Reader: confirmação de conta");
		String action = switch (purpose) {
			case "PASSWORD_RESET" -> "/password-reset";
			case "GOOGLE_EMAIL_CONFIRMATION" -> "/google/email-confirmation";
			default -> "/email-verification";
		};
		message.setText("Abra o link para continuar: " + baseUrl.replaceAll("/+$", "") + action + "?token=" + token);
		sender.send(message);
	}
}
