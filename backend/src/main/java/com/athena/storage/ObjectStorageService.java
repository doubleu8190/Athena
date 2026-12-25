package com.athena.storage;

import com.athena.common.CommonUtils;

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
            "skill-logs/",
            "graph-artifacts/");

    private static final Pattern BUCKET_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$");
    private static final Pattern OBJECT_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._/-]{0,1022}$");

    private final StorageProperties storageProperties;
    private volatile MinioClient minioClient;
    private volatile String verifiedBucket;
    private final Object initLock = new Object();

    @Autowired
    public ObjectStorageService(StorageProperties storageProperties) {
        this.storageProperties = storageProperties;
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
        if (size < 0) {
            validateKey(key);
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_size_invalid");
        }
        executeWithKey(key, "putStream", bucket -> {
            minioClient.putObject(
                    PutObjectArgs.builder()
                            .bucket(bucket)
                            .object(key)
                            .stream(stream, size, -1)
                            .contentType(contentType != null ? contentType : "application/octet-stream")
                            .build());
            return null;
        });
    }

    public InputStream getStream(String key) {
        return executeWithKey(
                key,
                "getStream",
                bucket -> minioClient.getObject(
                        GetObjectArgs.builder().bucket(bucket).object(key).build()));
    }

    public byte[] getRange(String key, long offset, long length) {
        validateKey(key);
        if (offset < 0 || length < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_range_invalid");
        }
        return executeWithKey(key, "getRange", bucket -> {
            try (GetObjectResponse response = minioClient.getObject(
                    GetObjectArgs.builder()
                            .bucket(bucket)
                            .object(key)
                            .offset(offset)
                            .length(length)
                            .build())) {
                return response.readNBytes((int) Math.min(length, Integer.MAX_VALUE));
            }
        });
    }

    public byte[] getBytes(String key, int maximumBytes) {
        validateKey(key);
        if (maximumBytes < 1) {
            throw new IllegalArgumentException("file_storage_read_limit_invalid");
        }
        return executeWithKey(key, "getBytes", bucket -> {
            try (GetObjectResponse response = minioClient.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                byte[] data = response.readNBytes(maximumBytes + 1);
                if (data.length > maximumBytes) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "file_storage_object_too_large");
                }
                return data;
            }
        });
    }

    public ObjectStat stat(String key) {
        return executeWithKey(key, "stat", bucket -> {
            try {
                StatObjectResponse stat = minioClient.statObject(
                        StatObjectArgs.builder().bucket(bucket).object(key).build());
                return new ObjectStat(stat.size(), stat.contentType());
            } catch (ErrorResponseException e) {
                if (isMissingObjectError(e)) {
                    return null;
                }
                throw e;
            }
        });
    }

    public void delete(String key) {
        executeWithKey(key, "delete", bucket -> {
            try {
                minioClient.removeObject(
                        RemoveObjectArgs.builder().bucket(bucket).object(key).build());
            } catch (ErrorResponseException e) {
                if (!isMissingObjectError(e)) {
                    throw e;
                }
            }
            return null;
        });
    }

    public List<ObjectItem> list(String prefix, String startAfter, int maxItems) {
        if (prefix == null || ALLOWED_PREFIXES.stream().noneMatch(prefix::startsWith)) {
            throw new IllegalArgumentException("file_storage_prefix_invalid");
        }
        if (maxItems < 1 || maxItems > 1000) {
            throw new IllegalArgumentException("file_storage_list_limit_invalid");
        }
        return executeInBucket("list", bucket -> {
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
        });
    }

    @FunctionalInterface
    private interface BucketAction<T> {
        T execute(String bucket) throws Exception;
    }

    private <T> T executeWithKey(String key, String operation, BucketAction<T> action) {
        validateKey(key);
        return executeInBucket(operation, action);
    }

    private <T> T executeInBucket(String operation, BucketAction<T> action) {
        String bucket = ensureReady();
        try {
            return action.execute(bucket);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw storageUnavailable(operation, e);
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
        if (ALLOWED_PREFIXES.stream().noneMatch(key::startsWith)) {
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
            String endpoint = CommonUtils.trimToNull(storageProperties.endpoint());
            String accessKey = CommonUtils.trimToNull(storageProperties.accessKey());
            String secretKey = CommonUtils.trimToNull(storageProperties.secretKey());
            String bucket = CommonUtils.trimToNull(storageProperties.bucket());
            if (endpoint == null
                    || accessKey == null
                    || secretKey == null
                    || bucket == null
                    || !isValidBucket(bucket)) {
                throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
            }
            String fullEndpoint = resolveEndpoint(endpoint, storageProperties.secure());
            try {
                MinioClient client = MinioClient.builder()
                        .endpoint(fullEndpoint)
                        .credentials(accessKey, secretKey)
                        .build();
                if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                    log.warn("file_storage_bucket_missing bucket={}", bucket);
                    throw new DomainException(
                            HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
                }
                this.minioClient = client;
                this.verifiedBucket = bucket;
                return bucket;
            } catch (DomainException e) {
                throw e;
            } catch (Exception e) {
                throw storageUnavailable("ensureReady", e);
            }
        }
    }

    private static boolean isMissingObjectError(ErrorResponseException e) {
        String code = e.errorResponse() != null ? e.errorResponse().code() : "";
        return "NoSuchKey".equals(code) || "NoSuchObject".equals(code);
    }

    private static String resolveEndpoint(String endpoint, boolean secure) {
        if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            return endpoint;
        }
        return (secure ? "https://" : "http://") + endpoint;
    }

    private static boolean isValidBucket(String bucket) {
        return BUCKET_PATTERN.matcher(bucket).matches() && !bucket.contains("..");
    }

    private static DomainException storageUnavailable(String operation, Exception cause) {
        log.warn(
                "file_storage_operation_failed operation={} exception_type={}",
                operation,
                cause.getClass().getSimpleName());
        return new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
    }

    public record ObjectStat(long sizeBytes, String contentType) {
    }

    public record ObjectItem(String objectKey, long sizeBytes, Instant lastModified) {
    }
}
