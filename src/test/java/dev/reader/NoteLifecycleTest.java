package dev.reader;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class NoteLifecycleTest {
	@Test
	void productNotesCanBeEditedAndKeepBoundedHistory() throws Exception {
		try (var app = start(Map.of(
				"server.port", "0",
				"spring.datasource.url", "jdbc:h2:mem:note-lifecycle",
				"reader.notes.versions.max-history", "2"))) {
			NoteLifecycleAssertions.verify(((WebServerApplicationContext) app).getWebServer().getPort(), app.getBean(JdbcTemplate.class), app.getBean(TrashPurge.class));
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
				{"reader.trash.empty-token-seconds", "0"},
				{"reader.trash.empty-token-seconds", "3601"}}) {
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
		return builder.initializers(context -> context.getEnvironment().getPropertySources()
				.addFirst(new MapPropertySource("note-lifecycle", properties))).run();
	}
}
