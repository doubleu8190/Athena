package com.athena.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.storage.ObjectStorageService.ObjectItem;
import com.athena.storage.ObjectStorageService.ObjectStat;
import com.athena.web.DomainException;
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
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.util.List;
import okhttp3.Headers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ObjectStorageServiceTest {

    private AthenaProperties.StorageProperties props;
    private MinioClient minioClient;
    private ObjectStorageService service;

    @BeforeEach
    void setUp() {
        props = new AthenaProperties.StorageProperties();
        props.setEndpoint("http://localhost:9000");
        props.setAccessKey("ak");
        props.setSecretKey("sk");
        props.setBucket("athena-bucket");
        minioClient = mock(MinioClient.class);
        service = new ObjectStorageService(props, minioClient);
    }

    @Test
    void validateKey_acceptsValidPrefixesAndRejectsTraversalOrInvalidChars() {
        ObjectStorageService.validateKey("session-files/u1/abc.txt");
        ObjectStorageService.validateKey("knowledge/a/b/c");
        ObjectStorageService.validateKey("skills/sk_1/pkg.zip");

        assertThatThrownBy(() -> ObjectStorageService.validateKey(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("unknown/file.txt")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge/../secret")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge/./a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge//a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ObjectStorageService.validateKey("knowledge/UPPER.txt")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unconfiguredStorage_throws503ServiceUnavailable() {
        AthenaProperties allProps = new AthenaProperties();
        ObjectStorageService unconfigured = new ObjectStorageService(allProps);
        assertThatThrownBy(() -> unconfigured.putBytes("knowledge/a", new byte[] {1}, "text/plain"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void putBytesAndPutStream_validatesInputsAndDelegatesToMinio() throws Exception {
        assertThatThrownBy(() -> service.putBytes("knowledge/a", null, "text/plain"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_size_invalid");

        assertThatThrownBy(() -> service.putStream("knowledge/a", new ByteArrayInputStream(new byte[0]), -1, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_size_invalid");

        service.putBytes("knowledge/a", "hi".getBytes(StandardCharsets.UTF_8), null);
        verify(minioClient).putObject(any(PutObjectArgs.class));

        when(minioClient.putObject(any(PutObjectArgs.class))).thenThrow(new RuntimeException("io err"));
        assertThatThrownBy(() -> service.putBytes("knowledge/a", "hi".getBytes(StandardCharsets.UTF_8), "text/plain"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable");
    }

    @Test
    void getStreamGetRangeAndGetBytes_workAndEnforceLimits() throws Exception {
        GetObjectResponse resp1 = new GetObjectResponse(
                Headers.of(), "athena-bucket", null, "knowledge/a",
                new ByteArrayInputStream("hello world".getBytes(StandardCharsets.UTF_8)));
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(resp1);
        try (InputStream is = service.getStream("knowledge/a")) {
            assertThat(new String(is.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("hello world");
        }

        // getRange validation + success
        assertThatThrownBy(() -> service.getRange("knowledge/a", -1, 5))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_range_invalid");
        assertThatThrownBy(() -> service.getRange("knowledge/a", 0, 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_range_invalid");

        GetObjectResponse resp2 = new GetObjectResponse(
                Headers.of(), "athena-bucket", null, "knowledge/a",
                new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(resp2);
        assertThat(new String(service.getRange("knowledge/a", 0, 5), StandardCharsets.UTF_8)).isEqualTo("hello");

        // getBytes validation + success + too large
        assertThatThrownBy(() -> service.getBytes("knowledge/a", 0))
                .isInstanceOf(IllegalArgumentException.class);

        GetObjectResponse resp3 = new GetObjectResponse(
                Headers.of(), "athena-bucket", null, "knowledge/a",
                new ByteArrayInputStream("12345".getBytes(StandardCharsets.UTF_8)));
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(resp3);
        assertThat(service.getBytes("knowledge/a", 5)).hasSize(5);

        GetObjectResponse resp4 = new GetObjectResponse(
                Headers.of(), "athena-bucket", null, "knowledge/a",
                new ByteArrayInputStream("123456".getBytes(StandardCharsets.UTF_8)));
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(resp4);
        assertThatThrownBy(() -> service.getBytes("knowledge/a", 5))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_object_too_large");

        when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(new RuntimeException("net err"));
        assertThatThrownBy(() -> service.getStream("knowledge/a"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable");
    }

    @Test
    void statAndDelete_handleSuccessNoSuchKeyAndErrors() throws Exception {
        StatObjectResponse statResp = mock(StatObjectResponse.class);
        when(statResp.size()).thenReturn(42L);
        when(statResp.contentType()).thenReturn("application/pdf");
        when(minioClient.statObject(any(StatObjectArgs.class))).thenReturn(statResp);
        ObjectStat stat = service.stat("knowledge/a");
        assertThat(stat).isEqualTo(new ObjectStat(42L, "application/pdf"));

        ErrorResponseException noSuchKey = mock(ErrorResponseException.class);
        ErrorResponse errResp = mock(ErrorResponse.class);
        when(errResp.code()).thenReturn("NoSuchKey");
        when(noSuchKey.errorResponse()).thenReturn(errResp);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenThrow(noSuchKey);
        assertThat(service.stat("knowledge/missing")).isNull();

        doThrow(noSuchKey).when(minioClient).removeObject(any(RemoveObjectArgs.class));
        service.delete("knowledge/missing"); // idempotent no-op

        ErrorResponseException otherErr = mock(ErrorResponseException.class);
        ErrorResponse errResp2 = mock(ErrorResponse.class);
        when(errResp2.code()).thenReturn("AccessDenied");
        when(otherErr.errorResponse()).thenReturn(errResp2);
        when(minioClient.statObject(any(StatObjectArgs.class))).thenThrow(otherErr);
        assertThatThrownBy(() -> service.stat("knowledge/denied"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable");

        doThrow(otherErr).when(minioClient).removeObject(any(RemoveObjectArgs.class));
        assertThatThrownBy(() -> service.delete("knowledge/denied"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable");
    }

    @Test
    @SuppressWarnings("unchecked")
    void list_validatesPrefixAndLimitAndReturnsItems() throws Exception {
        assertThatThrownBy(() -> service.list("bad/", null, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.list("knowledge/", null, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.list("knowledge/", null, 1001)).isInstanceOf(IllegalArgumentException.class);

        Item item1 = mock(Item.class);
        when(item1.objectName()).thenReturn("knowledge/1");
        when(item1.size()).thenReturn(10L);
        when(item1.lastModified()).thenReturn(ZonedDateTime.parse("2026-12-05T10:00:00Z"));
        Result<Item> r1 = mock(Result.class);
        when(r1.get()).thenReturn(item1);

        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of(r1));
        List<ObjectItem> items = service.list("knowledge/", "knowledge/0", 1);
        assertThat(items).hasSize(1);
        assertThat(items.get(0).objectKey()).isEqualTo("knowledge/1");
        assertThat(items.get(0).sizeBytes()).isEqualTo(10L);

        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenThrow(new RuntimeException("boom"));
        assertThatThrownBy(() -> service.list("knowledge/", null, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable");
    }
}
