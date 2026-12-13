package com.athena.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.AthenaProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.storage.ObjectStorageService.ObjectItem;
import com.athena.storage.ObjectStorageService.ObjectStat;
import com.athena.web.DomainException;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;

class ObjectStorageServiceTest {

    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";

    @FunctionalInterface
    private interface MinioTestAction {
        void run(StorageProperties props, ObjectStorageService service) throws Exception;
    }

    @Test
    void validateKey_acceptsValidPrefixesAndRejectsTraversalOrInvalidChars() {
        ObjectStorageService.validateKey("session-files/u1/abc.txt");
        ObjectStorageService.validateKey("knowledge/a/b/c");
        ObjectStorageService.validateKey("skills/sk_1/pkg.zip");

        assertThatThrownBy(() -> ObjectStorageService.validateKey(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("unknown/file.txt"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge/../secret"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge/./a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge//a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge/UPPER.txt"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unconfiguredStorage_throws503ServiceUnavailable() {
        ObjectStorageService unconfigured = new ObjectStorageService(new StorageProperties());
        assertThatThrownBy(() -> unconfigured.putBytes("knowledge/a", new byte[] {1}, "text/plain"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void operations_rejectInvalidArgumentsBeforeTouchingMinio() {
        ObjectStorageService service = new ObjectStorageService(new StorageProperties());

        assertThatThrownBy(() -> service.putBytes("knowledge/a", null, "text/plain"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_size_invalid");
        assertThatThrownBy(
                        () ->
                                service.putStream(
                                        "knowledge/a", new ByteArrayInputStream(new byte[0]), -1, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_size_invalid");
        assertThatThrownBy(() -> service.getRange("knowledge/a", -1, 5))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_range_invalid");
        assertThatThrownBy(() -> service.getRange("knowledge/a", 0, 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_range_invalid");
        assertThatThrownBy(() -> service.getBytes("knowledge/a", 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.list("bad/", null, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.list("knowledge/", null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.list("knowledge/", null, 1001))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void crudRangeListAndIdempotentDelete_workAgainstRealMinio() throws Exception {
        withRealMinio((props, service) -> {
            String prefix = "knowledge/it-" + UUID.randomUUID().toString().replace("-", "") + "/";
            String keyA = prefix + "a.txt";
            String keyB = prefix + "b.txt";
            String missingKey = prefix + "missing.txt";
            try {
                service.putBytes(keyA, "hello world".getBytes(StandardCharsets.UTF_8), "text/plain");
                byte[] bBytes = "123456".getBytes(StandardCharsets.UTF_8);
                service.putStream(keyB, new ByteArrayInputStream(bBytes), bBytes.length, null);

                try (InputStream is = service.getStream(keyA)) {
                    assertThat(new String(is.readAllBytes(), StandardCharsets.UTF_8))
                            .isEqualTo("hello world");
                }
                assertThat(new String(service.getRange(keyA, 0, 5), StandardCharsets.UTF_8))
                        .isEqualTo("hello");
                assertThat(service.getBytes(keyB, 6)).hasSize(6);
                assertThatThrownBy(() -> service.getBytes(keyB, 5))
                        .isInstanceOf(DomainException.class)
                        .hasMessage("file_storage_object_too_large");

                ObjectStat statA = service.stat(keyA);
                assertThat(statA).isNotNull();
                assertThat(statA.sizeBytes()).isEqualTo(11L);
                assertThat(statA.contentType()).startsWith("text/plain");
                assertThat(service.stat(missingKey)).isNull();

                List<ObjectItem> allItems = service.list(prefix, null, 10);
                assertThat(allItems).extracting(ObjectItem::objectKey).containsExactly(keyA, keyB);

                List<ObjectItem> pageAfterA = service.list(prefix, keyA, 1);
                assertThat(pageAfterA).hasSize(1);
                assertThat(pageAfterA.get(0).objectKey()).isEqualTo(keyB);
                assertThat(pageAfterA.get(0).sizeBytes()).isEqualTo(6L);

                service.delete(keyA);
                assertThat(service.stat(keyA)).isNull();
                service.delete(missingKey);
            } finally {
                deleteQuietly(service, keyA);
                deleteQuietly(service, keyB);
            }
        });
    }

    @Test
    void missingBucket_throws503ServiceUnavailableAgainstRealMinio() throws Exception {
        withRealMinio((props, ignored) -> {
            StorageProperties missingBucketProps = new StorageProperties();
            missingBucketProps.setEndpoint(props.getEndpoint());
            missingBucketProps.setAccessKey(props.getAccessKey());
            missingBucketProps.setSecretKey(props.getSecretKey());
            missingBucketProps.setSecure(props.isSecure());
            missingBucketProps.setBucket(
                    "athena-missing-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));

            ObjectStorageService missingService = new ObjectStorageService(missingBucketProps);
            assertThatThrownBy(() -> missingService.stat("knowledge/a.txt"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("file_storage_unavailable")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        });
    }

    private static void withRealMinio(MinioTestAction action) throws Exception {
        StorageProperties storageProps = loadStorageProperties();
        String endpoint = storageProps.getEndpoint().trim();
        String fullEndpoint =
                endpoint.startsWith("http://") || endpoint.startsWith("https://")
                        ? endpoint
                        : (storageProps.isSecure() ? "https://" : "http://") + endpoint;

        OkHttpClient probeHttp =
                new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(Duration.ofSeconds(5))
                        .writeTimeout(Duration.ofSeconds(5))
                        .build();
        try {
            MinioClient adminClient =
                    MinioClient.builder()
                            .endpoint(fullEndpoint)
                            .credentials(storageProps.getAccessKey(), storageProps.getSecretKey())
                            .httpClient(probeHttp)
                            .build();
            try {
                boolean exists =
                        adminClient.bucketExists(
                                BucketExistsArgs.builder().bucket(storageProps.getBucket()).build());
                if (!exists) {
                    adminClient.makeBucket(
                            MakeBucketArgs.builder().bucket(storageProps.getBucket()).build());
                }
            } catch (Exception e) {
                if (isMinioRequired()) {
                    fail(
                            "MinIO is required for integration tests ("
                                    + fullEndpoint
                                    + "): "
                                    + e.getMessage(),
                            e);
                }
                Assumptions.assumeTrue(false, "MinIO unavailable: " + e.getMessage());
                return;
            }
            action.run(storageProps, new ObjectStorageService(storageProps));
        } finally {
            probeHttp.dispatcher().executorService().shutdown();
            probeHttp.connectionPool().evictAll();
        }
    }

    private static StorageProperties loadStorageProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind("athena", AthenaProperties.class).get().getStorage();
    }

    private static boolean isMinioRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_MINIO_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_MINIO_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static void deleteQuietly(ObjectStorageService service, String key) {
        try {
            service.delete(key);
        } catch (Exception ignored) {
            // best-effort cleanup
        }
    }
}
