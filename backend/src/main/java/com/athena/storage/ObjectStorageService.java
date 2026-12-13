package com.athena.storage;

import com.athena.config.properties.StorageProperties;
import com.athena.web.DomainException;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.Item;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class ObjectStorageService {

    private static final Logger log = LoggerFactory.getLogger(ObjectStorageService.class);

    public static final Set<String> ALLOWED_PREFIXES = Set.of(
            "session-files/",
            "session-files-extracted/",
            "session-artifacts/",
            "knowledge/",
            "skills/",
            "skill-logs/");

    private static final Pattern BUCKET_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$");
    private static final Pattern OBJECT_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._/-]{0,1022}$");

    private final StorageProperties storageProperties;
    private volatile MinioClient minioClient;
    private volatile String verifiedBucket;
    private final Object initLock = new Object();

    @Autowired
    public ObjectStorageService(StorageProperties storageProperties) {
        this.storageProperties = Objects.requireNonNull(storageProperties, "storageProperties must not be null");
    }

    public void putBytes(String key, byte[] content, String contentType) {
        validateKey(key);
        if (content == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_size_invalid");
        }
        try (ByteArrayInputStream stream = new ByteArrayInputStream(content)) {
            putStream(key, stream, content.length, contentType);
        } catch (IOException e) {
            throw storageUnavailable("putBytes", e);
        }
    }

    public void putStream(String key, InputStream stream, long size, String contentType) {
        validateKey(key);
        if (size < 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_size_invalid");
        }
        String bucket = ensureReady();
        try {
            minioClient.putObject(
                    PutObjectArgs.builder()
                            .bucket(bucket)
                            .object(key)
                            .stream(stream, size, -1)
                            .contentType(contentType != null ? contentType : "application/octet-stream")
                            .build());
        } catch (Exception e) {
            throw storageUnavailable("putStream", e);
        }
    }

    public InputStream getStream(String key) {
        validateKey(key);
        String bucket = ensureReady();
        try {
            return minioClient.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (Exception e) {
            throw storageUnavailable("getStream", e);
        }
    }

    public byte[] getRange(String key, long offset, long length) {
        validateKey(key);
        if (offset < 0 || length < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_range_invalid");
        }
        String bucket = ensureReady();
        try (GetObjectResponse response = minioClient.getObject(
                GetObjectArgs.builder()
                        .bucket(bucket)
                        .object(key)
                        .offset(offset)
                        .length(length)
                        .build())) {
            return response.readNBytes((int) Math.min(length, Integer.MAX_VALUE));
        } catch (Exception e) {
            throw storageUnavailable("getRange", e);
        }
    }

    public byte[] getBytes(String key, int maximumBytes) {
        validateKey(key);
        if (maximumBytes < 1) {
            throw new IllegalArgumentException("file_storage_read_limit_invalid");
        }
        String bucket = ensureReady();
        try (GetObjectResponse response = minioClient.getObject(
                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            byte[] data = response.readNBytes(maximumBytes + 1);
            if (data.length > maximumBytes) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_object_too_large");
            }
            return data;
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw storageUnavailable("getBytes", e);
        }
    }

    public ObjectStat stat(String key) {
        validateKey(key);
        String bucket = ensureReady();
        try {
            StatObjectResponse stat = minioClient.statObject(
                    StatObjectArgs.builder().bucket(bucket).object(key).build());
            return new ObjectStat(stat.size(), stat.contentType());
        } catch (ErrorResponseException e) {
            if (isMissingObjectError(e)) {
                return null;
            }
            throw storageUnavailable("stat", e);
        } catch (Exception e) {
            throw storageUnavailable("stat", e);
        }
    }

    public void delete(String key) {
        validateKey(key);
        String bucket = ensureReady();
        try {
            minioClient.removeObject(
                    RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (ErrorResponseException e) {
            if (isMissingObjectError(e)) {
                return;
            }
            throw storageUnavailable("delete", e);
        } catch (Exception e) {
            throw storageUnavailable("delete", e);
        }
    }

    public List<ObjectItem> list(String prefix, String startAfter, int maxItems) {
        if (prefix == null || ALLOWED_PREFIXES.stream().noneMatch(prefix::startsWith)) {
            throw new IllegalArgumentException("file_storage_prefix_invalid");
        }
        if (maxItems < 1 || maxItems > 1000) {
            throw new IllegalArgumentException("file_storage_list_limit_invalid");
        }
        String bucket = ensureReady();
        try {
            ListObjectsArgs.Builder args = ListObjectsArgs.builder()
                    .bucket(bucket)
                    .prefix(prefix)
                    .recursive(true)
                    .maxKeys(maxItems);
            if (startAfter != null && !startAfter.isEmpty()) {
                args.startAfter(startAfter);
            }
            List<ObjectItem> items = new ArrayList<>();
            for (Result<Item> result : minioClient.listObjects(args.build())) {
                Item item = result.get();
                Instant lastModified = item.lastModified() != null ? item.lastModified().toInstant() : null;
                items.add(new ObjectItem(item.objectName(), item.size(), lastModified));
                if (items.size() >= maxItems) {
                    break;
                }
            }
            return items;
        } catch (Exception e) {
            throw storageUnavailable("list", e);
        }
    }

    public static void validateKey(String key) {
        if (key == null
                || !OBJECT_KEY_PATTERN.matcher(key).matches()
                || key.contains("//")) {
            throw new IllegalArgumentException("file_storage_key_invalid");
        }
        for (String part : key.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IllegalArgumentException("file_storage_key_invalid");
            }
        }
        boolean allowed = ALLOWED_PREFIXES.stream().anyMatch(key::startsWith);
        if (!allowed) {
            throw new IllegalArgumentException("file_storage_key_invalid");
        }
    }

    private String ensureReady() {
        if (minioClient != null && verifiedBucket != null) {
            return verifiedBucket;
        }
        synchronized (initLock) {
            if (minioClient != null && verifiedBucket != null) {
                return verifiedBucket;
            }
            ResolvedConfig config = resolveConfigOrThrow();
            try {
                MinioClient client = MinioClient.builder()
                        .endpoint(config.fullEndpoint())
                        .credentials(config.accessKey(), config.secretKey())
                        .build();
                boolean exists = client.bucketExists(
                        BucketExistsArgs.builder().bucket(config.bucket()).build());
                if (!exists) {
                    log.warn("file_storage_bucket_missing bucket={}", config.bucket());
                    throw new DomainException(
                            HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
                }
                this.minioClient = client;
                this.verifiedBucket = config.bucket();
                return config.bucket();
            } catch (DomainException e) {
                throw e;
            } catch (Exception e) {
                throw storageUnavailable("ensureReady", e);
            }
        }
    }

    private ResolvedConfig resolveConfigOrThrow() {
        String endpoint = trimToNull(storageProperties.getEndpoint());
        String accessKey = trimToNull(storageProperties.getAccessKey());
        String secretKey = trimToNull(storageProperties.getSecretKey());
        String bucket = trimToNull(storageProperties.getBucket());
        if (endpoint == null
                || accessKey == null
                || secretKey == null
                || bucket == null
                || !isValidBucket(bucket)) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
        }
        String scheme = storageProperties.isSecure() ? "https://" : "http://";
        String fullEndpoint = endpoint.startsWith("http://") || endpoint.startsWith("https://")
                ? endpoint
                : scheme + endpoint;
        return new ResolvedConfig(fullEndpoint, accessKey, secretKey, bucket);
    }

    private static boolean isMissingObjectError(ErrorResponseException e) {
        String code = e.errorResponse() != null ? e.errorResponse().code() : "";
        return "NoSuchKey".equals(code) || "NoSuchObject".equals(code);
    }

    private static boolean isValidBucket(String bucket) {
        return BUCKET_PATTERN.matcher(bucket).matches() && !bucket.contains("..");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static DomainException storageUnavailable(String operation, Exception cause) {
        log.warn(
                "file_storage_operation_failed operation={} exception_type={}",
                operation,
                cause.getClass().getSimpleName());
        return new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
    }

    private record ResolvedConfig(
            String fullEndpoint, String accessKey, String secretKey, String bucket) {
    }

    public record ObjectStat(long sizeBytes, String contentType) {
    }

    public record ObjectItem(String objectKey, long sizeBytes, Instant lastModified) {
    }
}
