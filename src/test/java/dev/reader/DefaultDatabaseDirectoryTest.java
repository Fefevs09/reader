package dev.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DefaultDatabaseDirectoryTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void createsPrivateDirectoryAndRefusesPermissiveExistingDirectoryWithoutModifyingIt() throws Exception {
		assumeTrue(Files.getFileStore(temporaryDirectory).supportsFileAttributeView("posix"));
		Path parent = temporaryDirectory.resolve(".reader-local");
		DefaultDatabaseDirectory.prepare(parent);
		Path data = parent.resolve("data");
		assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)));
		Path existingData = data.resolve("existing.mv.db");
		Files.writeString(existingData, "unchanged");
		Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwxr-xr-x"));
		var error = assertThrows(IllegalStateException.class, () -> DefaultDatabaseDirectory.prepare(parent));
		assertTrue(error.getMessage().contains("chmod 700"));
		assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)));
		assertEquals("unchanged", Files.readString(existingData));
	}
}
