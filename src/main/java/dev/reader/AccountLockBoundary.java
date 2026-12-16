package dev.reader;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@FunctionalInterface
interface AccountLockBoundary {
	void afterLock(JdbcTemplate jdbc, UUID owner);
}

@Component
final class NoOpAccountLockBoundary implements AccountLockBoundary {
	@Override
	public void afterLock(JdbcTemplate jdbc, UUID owner) {}
}
