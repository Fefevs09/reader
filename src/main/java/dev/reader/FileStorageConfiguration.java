package dev.reader;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration(proxyBeanMethods = false)
@Profile("!legacy")
@ConditionalOnProperty(name = "reader.files.enabled", havingValue = "true")
@EnableScheduling
class FileStorageConfiguration {
	private final Environment env;
	FileStorageConfiguration(Environment env) { this.env = env; }
	private String required(String name) { return env.getRequiredProperty("reader.files." + name); }
	private StaticCredentialsProvider credentials() {
		return StaticCredentialsProvider.create(AwsBasicCredentials.create(required("access-key"), required("secret-key")));
	}
	private Region region() { return Region.of(env.getProperty("reader.files.region", "us-east-1")); }
	private S3Configuration options() {
		return S3Configuration.builder().pathStyleAccessEnabled(env.getProperty("reader.files.path-style", Boolean.class, true)).build();
	}
	@Bean
	S3Client fileClient() {
		return S3Client.builder().region(region()).credentialsProvider(credentials()).endpointOverride(URI.create(required("endpoint")))
				.serviceConfiguration(options()).requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
				.overrideConfiguration(c -> c.apiCallTimeout(Duration.ofMinutes(2))).build();
	}
	@Bean
	S3Presigner fileSigner() {
		return S3Presigner.builder().region(region()).credentialsProvider(credentials()).serviceConfiguration(options())
				.endpointOverride(URI.create(env.getProperty("reader.files.public-endpoint", required("endpoint")))).build();
	}
	@Bean
	FileCatalog fileCatalog(org.springframework.jdbc.core.JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate tx) {
		return new FileCatalog(jdbc, tx, env.getProperty("reader.files.quota-bytes", Long.class, 512L << 20));
	}
	@Bean
	FileStorage fileStorage(S3Client client, S3Presigner signer, FileCatalog catalog) {
		return new FileStorage(client, signer, catalog, env);
	}
}
