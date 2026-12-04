package dev.reader;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class DefaultDatabaseDirectory {
	private static final String DEFAULT_URL = "jdbc:h2:file:./.reader-local/data/reader";
	private static final Set<PosixFilePermission> PRIVATE = PosixFilePermissions.fromString("rwx------");

	@Bean
	static BeanFactoryPostProcessor prepareDefaultDatabaseDirectory(Environment environment) {
		return factory -> {
			if (!environment.containsProperty("READER_DATABASE_URL")
					&& DEFAULT_URL.equals(environment.getProperty("spring.datasource.url"))) {
				prepare(Path.of(".reader-local"));
			}
		};
	}

	static void prepare(Path parent) {
		try {
			Path existingAncestor = parent.toAbsolutePath().getParent();
			if (existingAncestor == null) throw new IllegalArgumentException("Database parent must not be a filesystem root");
			if (!Files.getFileStore(existingAncestor).supportsFileAttributeView("posix")) {
				return; // On non-POSIX systems the operator must secure the directory.
			}
			createIfAbsent(parent);
			if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
				throw new IllegalStateException("The .reader-local parent must be a real directory");
			}
			Path data = parent.resolve("data");
			createIfAbsent(data);
			if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)
					|| !PRIVATE.containsAll(Files.getPosixFilePermissions(data, LinkOption.NOFOLLOW_LINKS))) {
				throw new IllegalStateException("Database directory must be a real private directory; stop the application and have its owner run chmod 700 .reader-local/data");
			}
		} catch (IOException e) {
			throw new IllegalStateException("Unable to prepare the private database directory", e);
		}
	}

	private static void createIfAbsent(Path path) throws IOException {
		try {
			Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PRIVATE));
		} catch (FileAlreadyExistsException ignored) {
			// Existing directories are inspected, never chmod'ed.
		}
	}
}
