package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

class SmtpChallengeDeliveryTest {
	@Test
	void adapterUsesConfiguredSenderAndHttpsLinkWithoutSendingExternally() {
		JavaMailSender sender = mock(JavaMailSender.class);
		var beans = new DefaultListableBeanFactory();
		beans.registerSingleton("mail", sender);
		var provider = beans.getBeanProvider(JavaMailSender.class);
		var disabled = new SmtpChallengeDelivery(provider, false, "reader@example.test", "https://reader.example.test");
		assertThrows(IllegalStateException.class, () -> disabled.send("user@example.test", "EMAIL_VERIFICATION", "synthetic-token"));
		var insecure = new SmtpChallengeDelivery(provider, true, "reader@example.test", "http://reader.example.test");
		assertThrows(IllegalStateException.class, () -> insecure.send("user@example.test", "EMAIL_VERIFICATION", "synthetic-token"));
		verify(sender, never()).send(any(SimpleMailMessage.class));
		var adapter = new SmtpChallengeDelivery(provider, true, "reader@example.test", "https://reader.example.test");
		adapter.send("user@example.test", "PASSWORD_RESET", "synthetic-token");
		var capture = ArgumentCaptor.forClass(SimpleMailMessage.class);
		verify(sender).send(capture.capture());
		assertEquals("reader@example.test", capture.getValue().getFrom());
		assertEquals("user@example.test", capture.getValue().getTo()[0]);
		assertTrue(capture.getValue().getText().contains("https://reader.example.test/password-reset?token=synthetic-token"));
		adapter.send("user@example.test", "GOOGLE_EMAIL_CONFIRMATION", "synthetic-google-proof");
		verify(sender, times(2)).send(capture.capture());
		assertTrue(capture.getValue().getText().contains("https://reader.example.test/google/email-confirmation?token=synthetic-google-proof"));
	}
}
