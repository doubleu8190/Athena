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

/**
 * 统一单私有桶对象存储服务（基于 MinIO SDK 封装，通过对象键前缀实现业务域隔离）。
 *
 * <p>未配置或底层不可用时统一抛出 DomainException(503, "file_storage_unavailable")。
 */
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

    private static final Pattern BUCKET_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$");
    private static final Pattern OBJECT_KEY_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9._/-]{0,1022}$");

    private final StorageProperties storageProperties;
    private volatile MinioClient minioClient;
    private volatile String verifiedBucket;
    private final Object initLock = new Object();

    @Autowired
    public ObjectStorageService(StorageProperties storageProperties) {
        this.storageProperties =
                Objects.requireNonNull(storageProperties, "storageProperties must not be null");
    }

    /**
     * 供单元测试注入自定义 MinioClient。
     */
    ObjectStorageService(
            StorageProperties storageProperties, MinioClient minioClient) {
        this.storageProperties =
                Objects.requireNonNull(storageProperties, "storageProperties must not be null");
        this.minioClient = minioClient;
        this.verifiedBucket = storageProperties.getBucket();
    }

    /**
     * 写入字节数组到指定前缀隔离键。
     */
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

    /**
     * 流式写入对象（已知长度）。
     */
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

    /**
     * 打开对象完整读取流（调用方负责关闭返回的 InputStream）。
     */
    public InputStream getStream(String key) {
        validateKey(key);
        String bucket = ensureReady();
        try {
            GetObjectResponse response = minioClient.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(key).build());
            return response;
        } catch (Exception e) {
            throw storageUnavailable("getStream", e);
        }
    }

    /**
     * 按字节区间读取对象片段。
     */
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

    /**
     * 读取完整对象字节并强制执行最大字节数上限，防止内存溢出。
     */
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

    /**
     * 查询对象元信息；对象不存在返回 null，存储异常抛出 503。
     */
    public ObjectStat stat(String key) {
        validateKey(key);
        String bucket = ensureReady();
        try {
            StatObjectResponse stat = minioClient.statObject(
                    StatObjectArgs.builder().bucket(bucket).object(key).build());
            return new ObjectStat(stat.size(), stat.contentType());
        } catch (ErrorResponseException e) {
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {
                return null;
            }
            throw storageUnavailable("stat", e);
        } catch (Exception e) {
            throw storageUnavailable("stat", e);
        }
    }

    /**
     * 幂等删除对象（对象不存在时静默成功）。
     */
    public void delete(String key) {
        validateKey(key);
        String bucket = ensureReady();
        try {
            minioClient.removeObject(
                    RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (ErrorResponseException e) {
            String code = e.errorResponse() != null ? e.errorResponse().code() : "";
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {
                return;
            }
            throw storageUnavailable("delete", e);
        } catch (Exception e) {
            throw storageUnavailable("delete", e);
        }
    }

    /**
     * 按前缀列举对象（最多返回 maxItems 条）。
     */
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
                Instant lastModified =
                        item.lastModified() != null ? item.lastModified().toInstant() : null;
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

    /**
     * 校验对象键格式、路径遍历安全及允许的业务域前缀。
     */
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
            String endpoint = trimToNull(storageProperties.getEndpoint());
            String accessKey = trimToNull(storageProperties.getAccessKey());
            String secretKey = trimToNull(storageProperties.getSecretKey());
            String bucket = trimToNull(storageProperties.getBucket());
            if (endpoint == null
                    || accessKey == null
                    || secretKey == null
                    || bucket == null
                    || !isValidBucket(bucket)) {
                throw new DomainException(
                        HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
            }
            try {
                String scheme = storageProperties.isSecure() ? "https://" : "http://";
                String fullEndpoint =
                        endpoint.startsWith("http://") || endpoint.startsWith("https://")
                                ? endpoint
                                : scheme + endpoint;
                MinioClient client = MinioClient.builder()
                        .endpoint(fullEndpoint)
                        .credentials(accessKey, secretKey)
                        .build();
                boolean exists = client.bucketExists(
                        BucketExistsArgs.builder().bucket(bucket).build());
                if (!exists) {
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

    public record ObjectStat(long sizeBytes, String contentType) {}

    public record ObjectItem(String objectKey, long sizeBytes, Instant lastModified) {}
}
