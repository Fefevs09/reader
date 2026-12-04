package dev.reader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class SafeLoggingTest {
	@Test
	void unexpectedFailureDoesNotLogExceptionMessageOrCause(CapturedOutput output) {
		new ApiProblemAdvice().handleUnexpected(new IllegalStateException("synthetic-secret-note", new RuntimeException("synthetic-cause")));
		String log = output.toString();
		assertTrue(log.contains("request.failure"));
		assertTrue(log.contains("IllegalStateException"));
		assertFalse(log.contains("synthetic-secret-note"));
		assertFalse(log.contains("synthetic-cause"));
	}
}
