package dev.reader;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

final class NoteRequestValidation {
	private NoteRequestValidation() {}

	static String content(JsonNode request) {
		JsonNode value = request.isObject() ? request.get("content") : null;
		if (value == null || !value.isTextual()) throw new IllegalArgumentException();
		String text = value.textValue();
		if (text.isBlank() || text.length() > 10000 || text.indexOf('\0') >= 0) throw new IllegalArgumentException();
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) throw new IllegalArgumentException();
			} else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException();
		}
		return text;
	}

	static UUID id(String id) {
		if (!id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
			throw new IllegalArgumentException();
		}
		return UUID.fromString(id);
	}
}
