package dev.reader;

import java.security.Principal;
import java.util.UUID;

record ProductPrincipal(UUID userId, UUID sessionId) implements Principal {
	@Override
	public String getName() { return userId.toString(); }
}
