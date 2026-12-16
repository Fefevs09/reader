package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;

class ProblemResponsesTest {
	@Test
	void permanentDeletionConfirmationsUseFixedProblemText() {
		var missing = ProblemResponses.body(HttpStatusCode.valueOf(428));
		assertEquals(428, missing.getStatus());
		assertEquals("Precondition Required", missing.getTitle());
		assertEquals("Confirm the permanent deletion with the X-Confirm-Delete header.", missing.getDetail());
		assertEquals(URI.create("about:blank"), missing.getType());
		assertFalse(missing.getDetail().toLowerCase().contains("sign-in"));
		var mismatch = ProblemResponses.body(HttpStatusCode.valueOf(412));
		assertEquals(412, mismatch.getStatus());
		assertEquals("Precondition Failed", mismatch.getTitle());
		assertEquals("The deletion confirmation does not match or has expired.", mismatch.getDetail());
		assertEquals(URI.create("about:blank"), mismatch.getType());
		assertFalse(mismatch.getDetail().toLowerCase().contains("sign-in"));
	}
}
