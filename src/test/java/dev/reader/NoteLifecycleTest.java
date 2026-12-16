package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(OutputCaptureExtension.class)
class NoteLifecycleTest {
	@Test
	void productNotesCanBeEditedAndKeepBoundedHistory() throws Exception {
		try (var app = start(Map.of(
				"server.port", "0",
				"spring.datasource.url", "jdbc:h2:mem:note-lifecycle",
				"reader.notes.versions.max-history", "2"))) {
			NoteLifecycleAssertions.verify(((WebServerApplicationContext) app).getWebServer().getPort(), app.getBean(JdbcTemplate.class), app.getBean(TrashPurge.class), app.getBean(FlippingAccountLockBoundary.class));
		}
	}

	@Test
	void legacyNotesExposeTimestampsWithoutEditOrHistory() throws Exception {
		try (var app = start(Map.of(
				"server.port", "0",
				"spring.datasource.url", "jdbc:h2:mem:note-legacy",
				"reader.auth.username", "alice",
				"reader.auth.password", "test-password"), "legacy")) {
			NoteLifecycleAssertions.verifyLegacy(((WebServerApplicationContext) app).getWebServer().getPort(), app.getBean(JdbcTemplate.class), "alice", "test-password");
		}
	}

	@Test
	void invalidVersionHistoryLimitFailsStartup() {
		for (String value : new String[] {"0", "1001"}) {
			ConfigurableApplicationContext app = null;
			RuntimeException failure = null;
			try {
				app = start(Map.of(
						"server.port", "0",
						"spring.datasource.url", "jdbc:h2:mem:note-history-" + value,
						"reader.notes.versions.max-history", value));
			} catch (RuntimeException ex) {
				failure = ex;
			}
			if (app != null) app.close();
			assertTrue(failure != null && causedByHistoryLimit(failure), String.valueOf(failure));
		}
	}

	@Test
	void invalidTrashSettingsFailStartup() {
		for (String[] setting : new String[][] {
				{"reader.trash.retention-days", "0"},
				{"reader.trash.retention-days", "3651"},
				{"reader.trash.purge-ms", "999"},
				{"reader.trash.purge-initial-delay-ms", "999"},
				{"reader.trash.empty-token-seconds", "0"},
				{"reader.trash.empty-token-seconds", "3601"},
				{"reader.account.delete-confirmation-grace-until", "tomorrow"}}) {
			ConfigurableApplicationContext app = null;
			RuntimeException failure = null;
			try {
				app = start(Map.of(
						"server.port", "0",
						"spring.datasource.url", "jdbc:h2:mem:trash-" + setting[0].replace('.', '-') + "-" + setting[1],
						setting[0], setting[1]));
			} catch (RuntimeException ex) {
				failure = ex;
			}
			if (app != null) app.close();
			assertTrue(failure != null && causedBy(failure, setting[0]), setting[0] + "=" + setting[1] + " " + failure);
		}
	}

	@Test
	void pastGraceStillRequiresConfirmation() throws Exception {
		try (var app = start(Map.of(
				"server.port", "0",
				"spring.datasource.url", "jdbc:h2:mem:grace-past",
				"reader.account.delete-confirmation-grace-until", Instant.now().minus(1, ChronoUnit.DAYS).toString()))) {
			NoteLifecycleAssertions.assertClosedGrace(((WebServerApplicationContext) app).getWebServer().getPort(), app.getBean(JdbcTemplate.class));
		}
	}

	@Test
	void unconfirmedDeletionDuringGraceDoesNotLogIdentifiers(CapturedOutput output) throws Exception {
		try (var app = start(Map.of(
				"server.port", "0",
				"spring.datasource.url", "jdbc:h2:mem:grace-open",
				"reader.account.delete-confirmation-grace-until", Instant.now().plus(2, ChronoUnit.DAYS).toString()))) {
			String[] identity = NoteLifecycleAssertions.assertOpenGrace(((WebServerApplicationContext) app).getWebServer().getPort(), app.getBean(JdbcTemplate.class));
			String eventLine = output.toString().lines().filter(line -> line.contains("account.delete.unconfirmed")).findFirst().orElseThrow();
			int found = 0;
			for (int from = 0; (from = output.toString().indexOf("account.delete.unconfirmed", from)) >= 0; from++) found++;
			assertEquals(1, found);
			for (String secret : identity) assertFalse(eventLine.contains(secret));
		}
	}

	@Test
	void firstPurgeRunsAfterInitialDelayRatherThanPurgeInterval() throws Exception {
		try (var app = start(Map.of(
				"server.port", "0",
				"spring.datasource.url", "jdbc:h2:mem:purge-delay",
				"reader.trash.purge-initial-delay-ms", "1000",
				"reader.trash.purge-ms", "120000"))) {
			var jdbc = app.getBean(JdbcTemplate.class);
			UUID user = UUID.randomUUID();
			UUID note = UUID.randomUUID();
			jdbc.update("INSERT INTO reader_users (id,email,email_verified) VALUES (?,?,?)", user, "purge-delay@example.test", true);
			jdbc.update("INSERT INTO notes (id,owner_user_id,content,deleted_at,trash_seq) VALUES (?,?,?,?,?)",
					note, user, "expired", Timestamp.from(Instant.now().minus(31, ChronoUnit.DAYS)), 1L);
			Thread.sleep(250);
			assertEquals(1, count(jdbc, note));
			long started = System.nanoTime();
			while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(8) && count(jdbc, note) == 1) Thread.sleep(100);
			assertEquals(0, count(jdbc, note));
			assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 30_000);
		}
	}

	private static int count(JdbcTemplate jdbc, UUID note) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM notes WHERE id=?", Integer.class, note);
	}

	private static boolean causedByHistoryLimit(Throwable error) {
		return causedBy(error, "reader.notes.versions.max-history");
	}

	private static boolean causedBy(Throwable error, String text) {
		for (Throwable cursor = error; cursor != null; cursor = cursor.getCause()) {
			if (cursor instanceof IllegalArgumentException && cursor.getMessage() != null && cursor.getMessage().contains(text)) return true;
		}
		return false;
	}

	private static ConfigurableApplicationContext start(Map<String, Object> properties, String... profiles) {
		var builder = new SpringApplicationBuilder(ReaderApplication.class);
		if (profiles.length > 0) builder.profiles(profiles);
		return builder.initializers(context -> {
			context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("note-lifecycle", properties));
			AccountLockBoundaryOverride.install(context);
		}).run();
	}
}
