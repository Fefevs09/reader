package dev.reader;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;

final class FileStorage {
	enum Category { IMAGE, PDF, COVER, THUMBNAIL }
	record Upload(
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) Category category,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String mediaType,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") long size,
			@Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "^[0-9a-f]{64}$") String sha256,
			@Schema(nullable = true) UUID sourceId,
			@Schema(nullable = true) UUID noteId) {}
	record Link(UUID id, String url, Map<String, List<String>> signedHeaders, Instant expiresAt) {
		@Override public String toString() { return "File link " + id; }
	}
	record Limit(int bytes, int pixels) {}
	private final Map<Category, Limit> limits;
	private final S3Client client;
	private final S3Presigner signer;
	private final FileCatalog catalog;
	private final String bucket;
	private final Duration putTtl;
	private final Duration getTtl;
	private static final long LEASE_SECONDS = 300;
	static final String PRIVATE_CACHE = "private, no-store";

	FileStorage(S3Client client, S3Presigner signer, FileCatalog catalog, Environment env) {
		this.client = client;
		this.signer = signer;
		this.catalog = catalog;
		bucket = env.getRequiredProperty("reader.files.bucket");
		limits = Map.of(Category.IMAGE, limit(env, "image", 10 << 20, 4096), Category.PDF, limit(env, "pdf", 25 << 20, 0),
				Category.COVER, limit(env, "cover", 2 << 20, 2048), Category.THUMBNAIL, limit(env, "thumbnail", 512 << 10, 512));
		putTtl = ttl(env, "put", 300);
		getTtl = ttl(env, "get", 120);
	}
	private static Duration ttl(Environment env, String method, int seconds) {
		int value = env.getProperty("reader.files." + method + "-ttl-seconds", Integer.class, seconds);
		if (value < 1 || value > 3600) throw new IllegalArgumentException("Invalid signing TTL");
		return Duration.ofSeconds(value);
	}
	private static Limit limit(Environment env, String category, int bytes, int pixels) {
		String prefix = "reader.files." + category;
		var limit = new Limit(env.getProperty(prefix + "-bytes", Integer.class, bytes), env.getProperty(prefix + "-pixels", Integer.class, pixels));
		if (limit.bytes() < 1 || limit.bytes() == Integer.MAX_VALUE || (pixels > 0 && limit.pixels() < 1)) throw new IllegalArgumentException("Invalid file limits");
		return limit;
	}
	private FileCatalog.Metadata metadata(Upload u, String state) {
		if (u.category() == null || u.mediaType() == null || u.sha256() == null || !u.sha256().matches("[0-9a-f]{64}") || u.size() < 1) throw FileCatalog.error(HttpStatus.BAD_REQUEST);
		if (u.size() > limits.get(u.category()).bytes()) throw FileCatalog.error(HttpStatus.PAYLOAD_TOO_LARGE);
		boolean valid = u.category() == Category.PDF ? "application/pdf".equals(u.mediaType()) :
				"image/png".equals(u.mediaType()) || "image/jpeg".equals(u.mediaType());
		if (!valid) throw FileCatalog.error(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
		return new FileCatalog.Metadata(UUID.randomUUID(), u.category().name(), u.mediaType(), u.size(), u.sha256(), u.sourceId(), u.noteId(), state);
	}
	FileCatalog.Metadata direct(UUID owner, Upload upload, InputStream input) throws IOException {
		var m = metadata(upload, "FINALIZING");
		var now = Instant.now();
		var row = catalog.reserve(owner, m, null, now, now.plusSeconds(LEASE_SECONDS));
		return publish(owner, row, input);
	}
	Link initiate(UUID owner, Upload upload) {
		var m = metadata(upload, "PENDING");
		String key = "reader/files/stage/" + m.id();
		var signed = signer.presignPutObject(p -> p.signatureDuration(putTtl).putObjectRequest(r -> r.bucket(bucket)
				.key(key).contentType(m.mediaType()).contentLength(m.size())));
		catalog.reserve(owner, m, key, signed.expiration(), signed.expiration().plusSeconds(LEASE_SECONDS));
		return link(m.id(), signed);
	}
	FileCatalog.Metadata complete(UUID owner, UUID id) throws IOException {
		var row = catalog.claim(owner, id, LEASE_SECONDS);
		ResponseInputStream<GetObjectResponse> stream;
		try { stream = client.getObject(r -> r.bucket(bucket).key(row.stage())); }
		catch (SdkException ex) {
			catalog.abort(owner, id);
			throw FileCatalog.error(ex instanceof S3Exception s && s.statusCode() == 404 ? HttpStatus.CONFLICT : HttpStatus.SERVICE_UNAVAILABLE);
		}
		try (stream) {
			try {
				if (stream.response().contentLength() != row.file().size()) {
					catalog.abort(owner, id);
					throw FileCatalog.error(HttpStatus.BAD_REQUEST);
				}
				return publish(owner, row, stream);
			} catch (IOException | RuntimeException failure) {
				stream.abort();
				throw failure;
			}
		}
	}
	private FileCatalog.Metadata publish(UUID owner, FileCatalog.Entry row, InputStream stream) throws IOException {
		var m = row.file();
		try {
			byte[] verified = FilePayload.read(stream, m, limits.get(Category.valueOf(m.category())).pixels());
			client.putObject(r -> r.bucket(bucket).key(row.target()).contentType(m.mediaType()).contentDisposition("attachment")
					.cacheControl(PRIVATE_CACHE), RequestBody.fromBytes(verified));
			return catalog.ready(owner, m.id());
		} catch (IOException | RuntimeException failure) {
			catalog.abort(owner, m.id());
			if (failure instanceof SdkException) throw FileCatalog.error(HttpStatus.SERVICE_UNAVAILABLE);
			throw failure;
		}
	}
	private FileCatalog.Entry ready(UUID owner, UUID id) {
		var row = catalog.get(owner, id);
		if (!row.file().state().equals("READY")) throw FileCatalog.error(HttpStatus.CONFLICT);
		return row;
	}
	private GetObjectRequest request(FileCatalog.Entry row) {
		return GetObjectRequest.builder().bucket(bucket).key(row.target()).build();
	}
	Link download(UUID owner, UUID id) {
		var request = request(ready(owner, id));
		return link(id, signer.presignGetObject(p -> p.signatureDuration(getTtl).getObjectRequest(request)));
	}
	private Link link(UUID id, PresignedRequest signed) {
		return new Link(id, signed.url().toExternalForm(), signed.signedHeaders(), signed.expiration());
	}
	void stream(UUID owner, UUID id, jakarta.servlet.http.HttpServletResponse response) throws IOException {
		var row = ready(owner, id);
		try (var stream = client.getObject(request(row))) {
			response.setContentType(row.file().mediaType());
			response.setContentLengthLong(row.file().size());
			response.setHeader("Content-Disposition", "attachment");
			response.setHeader("Cache-Control", PRIVATE_CACHE);
			response.setHeader("X-Content-Type-Options", "nosniff");
			try { stream.transferTo(response.getOutputStream()); }
			catch (IOException disconnected) { stream.abort(); throw disconnected; }
		} catch (SdkException ex) { throw FileCatalog.error(HttpStatus.SERVICE_UNAVAILABLE); }
	}

	@Scheduled(initialDelayString = "${reader.files.cleanup-ms:60000}", fixedDelayString = "${reader.files.cleanup-ms:60000}")
	void clean() {
		catalog.expire();
		for (String key : catalog.due()) {
			try {
				if (deleteUnreferenced(key)) catalog.acknowledge(key);
			} catch (SdkException retryNextPass) { /* Durable entry remains due. */ }
		}
		// A PUT admitted before expiry can finish after a successful outbox deletion.
		sweep(Instant.now().minusSeconds(LEASE_SECONDS));
	}
	void sweep(Instant olderThan) {
		var objects = client.listObjectsV2Paginator(r -> r.bucket(bucket).prefix("reader/files/"));
		for (var object : objects.contents()) {
			if (object.lastModified().isBefore(olderThan)) deleteUnreferenced(object.key());
		}
	}
	private boolean deleteUnreferenced(String key) {
		if (!key.matches("reader/files/(stage|final)/[a-f0-9-]{36}") || !catalog.unreferenced(key)) return false;
		client.deleteObject(r -> r.bucket(bucket).key(key));
		return true;
	}
}
