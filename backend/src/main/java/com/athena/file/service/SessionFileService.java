package com.athena.file.service;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.DownloadedFileStream;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileValidator.DecodedUtf8Prefix;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * 会话文件上传、列表、元数据、安全预览、流式下载与文本分片读取服务。
 */
@Service
public class SessionFileService {

    public static final long MAX_SESSION_FILE_BYTES = 50L * 1024 * 1024;
    public static final int MAX_SESSION_FILES = 100;
    public static final int MAX_TEXT_READ_LIMIT = 64 * 1024;

    private final SessionFileMapper sessionFileMapper;
    private final SessionMapper sessionMapper;
    private final ObjectStorageService objectStorageService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public SessionFileService(
            SessionFileMapper sessionFileMapper,
            SessionMapper sessionMapper,
            ObjectStorageService objectStorageService,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.sessionFileMapper = sessionFileMapper;
        this.sessionMapper = sessionMapper;
        this.objectStorageService = objectStorageService;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * 幂等上传会话文件：先校验安全文件名、大小、MIME 与内容签名，再写私有存储并在配额锁内落库。
     */
    public SessionFileResponse upload(
            String sessionId,
            String ownerId,
            String idempotencyKey,
            MultipartFile multipartFile) {
        String validKey = SessionFileValidator.validateIdempotencyKey(idempotencyKey);
        if (multipartFile == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_upload_invalid");
        }
        String safeFilename = SessionFileValidator.sanitizeFilename(multipartFile.getOriginalFilename());
        validateDeclaredFileSize(multipartFile.getSize());

        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("athena-upload-", ".tmp");
            long actualSize = copyMultipartToTemp(multipartFile, tempFile);
            String mimeType = SessionFileValidator.validateFileType(
                    tempFile, safeFilename, multipartFile.getContentType());
            String sha256 = SessionFileValidator.sha256File(tempFile);
            String fingerprint = SessionFileValidator.uploadFingerprint(
                    sessionId, ownerId, safeFilename, mimeType, actualSize, sha256);

            requireVisibleSession(sessionId, ownerId);
            SessionFileResponse replay = findExistingUploadOrThrow(sessionId, ownerId, validKey, sha256, safeFilename);
            if (replay != null) {
                return replay;
            }

            return storeAndPublishUpload(
                    tempFile,
                    sessionId,
                    ownerId,
                    safeFilename,
                    mimeType,
                    actualSize,
                    sha256,
                    validKey,
                    fingerprint);
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_upload_invalid");
        } finally {
            SessionFileValidator.deleteTempQuietly(tempFile);
        }
    }

    /**
     * 幂等保存工具/沙盒执行产出的会话文件（source='artifact'），按 (source_call_id, output_index) 去重。
     */
    public SessionFileResponse saveArtifact(
            String sessionId,
            String ownerId,
            String sourceCallId,
            int outputIndex,
            String rawFilename,
            byte[] content) {
        validateArtifactArgs(sessionId, ownerId, sourceCallId, outputIndex, content);
        String safeFilename = SessionFileValidator.sanitizeFilename(rawFilename);
        requireVisibleSession(sessionId, ownerId);

        SessionFileEntity existingBefore = sessionFileMapper.findByArtifactOrigin(sourceCallId, outputIndex);
        if (existingBefore != null) {
            verifyArtifactOriginOwner(existingBefore, sessionId, ownerId);
            return SessionFileResponse.fromEntity(existingBefore);
        }

        String mimeType = SessionFileValidator.validateArtifactMimeType(safeFilename, content);
        String sha256 = Hashes.sha256Hex(content);
        String fileId = Ids.newId("file");
        String objectKey = "session-artifacts/" + sha256.substring(0, 2) + "/" + fileId;

        objectStorageService.putBytes(objectKey, content, mimeType);
        try {
            SessionFileEntity published = transactionTemplate.execute(
                    status -> publishArtifactInTx(
                            sessionId,
                            ownerId,
                            fileId,
                            safeFilename,
                            mimeType,
                            content.length,
                            sha256,
                            objectKey,
                            sourceCallId,
                            outputIndex));
            if (published == null) {
                throw new IllegalStateException("publish_artifact_returned_null");
            }
            if (!fileId.equals(published.getId())) {
                safeDeleteOrphan(objectKey);
            }
            return SessionFileResponse.fromEntity(published);
        } catch (RuntimeException ex) {
            safeDeleteOrphan(objectKey);
            throw ex;
        }
    }

    /**
     * 游标分页读取当前可见会话内的文件列表。
     */
    public SessionFileListResponse list(
            String sessionId, String ownerId, String afterFileId, int limit) {
        if (limit < 1 || limit > 100) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "session_file_page_invalid");
        }
        requireVisibleSession(sessionId, ownerId);

        Instant afterCreatedAt = null;
        String afterId = null;
        if (afterFileId != null && !afterFileId.isEmpty()) {
            SessionFileEntity cursor = loadCursorEntity(sessionId, ownerId, afterFileId);
            afterCreatedAt = cursor.getCreatedAt();
            afterId = cursor.getId();
        }

        List<SessionFileEntity> fetched = sessionFileMapper.listVisible(
                sessionId, ownerId, afterCreatedAt, afterId, limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<SessionFileEntity> pageRows = hasMore ? fetched.subList(0, limit) : fetched;
        List<SessionFileResponse> items = pageRows.stream()
                .map(SessionFileResponse::fromEntity)
                .toList();
        String nextAfterFileId = hasMore && !items.isEmpty() ? items.getLast().id() : null;
        return new SessionFileListResponse(items, nextAfterFileId);
    }

    /**
     * 读取已授权文件元数据。
     */
    public SessionFileResponse get(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        return SessionFileResponse.fromEntity(entity);
    }

    /**
     * 实时鉴权后打开下载流（先打开对象存储流，失败立即返回 503）。
     */
    public DownloadedFileStream openDownload(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        InputStream stream = objectStorageService.getStream(entity.getObjectKey());
        return new DownloadedFileStream(SessionFileResponse.fromEntity(entity), stream);
    }

    /**
     * 实时鉴权后打开安全位图内联预览流；非 PNG/JPEG/WEBP 返回 415。
     */
    public DownloadedFileStream openPreview(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        if (!SessionFileValidator.isSafeInlinePreviewMime(entity.getMimeType())) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_preview_unsupported");
        }
        InputStream stream = objectStorageService.getStream(entity.getObjectKey());
        return new DownloadedFileStream(SessionFileResponse.fromEntity(entity), stream);
    }

    /**
     * 按严格 UTF-8 字符边界分段读取纯文本原件或已提取的文档文本缓存。
     */
    public SessionFileContentResponse readText(
            String sessionId, String ownerId, String fileId, long offset, int limitBytes) {
        if (offset < 0 || limitBytes < 1 || limitBytes > MAX_TEXT_READ_LIMIT) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "session_file_range_invalid");
        }
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        String ext = SessionFileValidator.extensionOf(entity.getFilename());
        SessionFileResponse fileDto = SessionFileResponse.fromEntity(entity);

        if (SessionFileValidator.isTextExtension(ext)) {
            long totalBytes = entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L;
            return readUtf8Slice(
                    fileDto, entity.getObjectKey(), totalBytes, offset, limitBytes, "raw_text");
        }
        if (SessionFileValidator.isExtractableExtension(ext)) {
            return readExtractedDocument(entity, fileDto, offset, limitBytes);
        }
        throw new DomainException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_not_text");
    }

    static String sanitizeFilename(String rawFilename) {
        return SessionFileValidator.sanitizeFilename(rawFilename);
    }

    private SessionFileResponse storeAndPublishUpload(
            Path tempFile,
            String sessionId,
            String ownerId,
            String safeFilename,
            String mimeType,
            long actualSize,
            String sha256,
            String validKey,
            String fingerprint)
            throws IOException {
        String fileId = Ids.newId("file");
        String objectKey = "session-files/" + sha256.substring(0, 2) + "/" + fileId;

        try (InputStream stream = Files.newInputStream(tempFile)) {
            objectStorageService.putStream(objectKey, stream, actualSize, mimeType);
        }

        try {
            SessionFileEntity published = transactionTemplate.execute(
                    status -> publishUploadInTx(
                            sessionId,
                            ownerId,
                            fileId,
                            safeFilename,
                            mimeType,
                            actualSize,
                            sha256,
                            objectKey,
                            validKey,
                            fingerprint));
            if (published == null) {
                throw new IllegalStateException("publish_upload_returned_null");
            }
            if (!fileId.equals(published.getId())) {
                // 并发同键请求败者清理自己写入的孤儿对象
                safeDeleteOrphan(objectKey);
            }
            return SessionFileResponse.fromEntity(published);
        } catch (RuntimeException ex) {
            safeDeleteOrphan(objectKey);
            throw ex;
        }
    }

    private SessionFileEntity publishUploadInTx(
            String sessionId,
            String ownerId,
            String fileId,
            String filename,
            String mimeType,
            long sizeBytes,
            String sha256,
            String objectKey,
            String idempotencyKey,
            String fingerprint) {
        lockSessionForWrite(sessionId, ownerId);
        SessionFileEntity existing = sessionFileMapper.findUploadRequest(sessionId, ownerId, idempotencyKey);
        if (existing != null) {
            if (!fingerprint.equals(existing.getRequestFingerprint())) {
                throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
            }
            return existing;
        }
        ensureSessionFileQuota(sessionId);

        SessionFileEntity entity = buildBaseEntity(
                fileId,
                sessionId,
                ownerId,
                SessionFileSource.UPLOAD,
                filename,
                mimeType,
                sizeBytes,
                sha256,
                objectKey);
        entity.setIdempotencyKey(idempotencyKey);
        entity.setRequestFingerprint(fingerprint);
        sessionFileMapper.insert(entity);
        return entity;
    }

    private SessionFileEntity publishArtifactInTx(
            String sessionId,
            String ownerId,
            String fileId,
            String filename,
            String mimeType,
            long sizeBytes,
            String sha256,
            String objectKey,
            String sourceCallId,
            int outputIndex) {
        lockSessionForWrite(sessionId, ownerId);
        SessionFileEntity existing = sessionFileMapper.findByArtifactOrigin(sourceCallId, outputIndex);
        if (existing != null) {
            verifyArtifactOriginOwner(existing, sessionId, ownerId);
            return existing;
        }
        ensureSessionFileQuota(sessionId);

        SessionFileEntity entity = buildBaseEntity(
                fileId,
                sessionId,
                ownerId,
                SessionFileSource.ARTIFACT,
                filename,
                mimeType,
                sizeBytes,
                sha256,
                objectKey);
        entity.setSourceToolCallId(sourceCallId);
        entity.setOutputIndex(outputIndex);
        sessionFileMapper.insert(entity);
        return entity;
    }

    private SessionFileContentResponse readExtractedDocument(
            SessionFileEntity entity,
            SessionFileResponse fileDto,
            long offset,
            int limitBytes) {
        if (entity.getExtractionStatus() == FileExtractionStatus.FAILED) {
            String code = entity.getExtractionErrorCode() != null
                    ? entity.getExtractionErrorCode()
                    : "document_parse_failed";
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        if (entity.getExtractionStatus() != FileExtractionStatus.READY
                || entity.getExtractedTextObjectKey() == null
                || entity.getExtractedTextBytes() == null) {
            throw new DomainException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_not_text");
        }
        return readUtf8Slice(
                fileDto,
                entity.getExtractedTextObjectKey(),
                entity.getExtractedTextBytes(),
                offset,
                limitBytes,
                "extracted_document");
    }

    private SessionFileContentResponse readUtf8Slice(
            SessionFileResponse fileDto,
            String objectKey,
            long totalBytes,
            long offset,
            int limitBytes,
            String sourceKind) {
        if (offset > totalBytes) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_offset_invalid");
        }
        byte[] chunk = offset == totalBytes
                ? new byte[0]
                : objectStorageService.getRange(objectKey, offset, limitBytes);
        DecodedUtf8Prefix decoded = SessionFileValidator.decodeUtf8Slice(chunk);
        long nextOffset = offset + decoded.byteLength();
        return new SessionFileContentResponse(
                fileDto,
                sourceKind,
                offset,
                nextOffset,
                decoded.content(),
                nextOffset >= totalBytes,
                nextOffset < totalBytes);
    }

    private SessionFileResponse findExistingUploadOrThrow(
            String sessionId,
            String ownerId,
            String validKey,
            String sha256,
            String safeFilename) {
        SessionFileEntity existing = sessionFileMapper.findUploadRequest(sessionId, ownerId, validKey);
        if (existing == null) {
            return null;
        }
        if (!sha256.equals(existing.getContentSha256())
                || !safeFilename.equals(existing.getFilename())) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
        }
        return SessionFileResponse.fromEntity(existing);
    }

    private SessionFileEntity buildBaseEntity(
            String fileId,
            String sessionId,
            String ownerId,
            SessionFileSource source,
            String filename,
            String mimeType,
            long sizeBytes,
            String sha256,
            String objectKey) {
        SessionFileEntity entity = new SessionFileEntity();
        entity.setId(fileId);
        entity.setSessionId(sessionId);
        entity.setOwnerId(ownerId);
        entity.setSource(source);
        entity.setFilename(filename);
        entity.setLabel(null);
        entity.setMimeType(mimeType);
        entity.setSizeBytes(sizeBytes);
        entity.setContentSha256(sha256);
        entity.setObjectKey(objectKey);
        entity.setSourceToolCallId(null);
        entity.setOutputIndex(null);
        entity.setIdempotencyKey(null);
        entity.setRequestFingerprint(null);
        entity.setExtractionStatus(FileExtractionStatus.NONE);
        entity.setExtractedTextObjectKey(null);
        entity.setExtractedTextBytes(null);
        entity.setExtractionErrorCode(null);
        entity.setCreatedAt(clock.instant());
        return entity;
    }

    @SuppressWarnings("null")
    private void requireVisibleSession(String sessionId, String ownerId) {
        SessionEntity visible = sessionMapper.selectOne(
                new LambdaQueryWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sessionId)
                        .eq(SessionEntity::getOwnerId, ownerId)
                        .isNull(SessionEntity::getDeletedAt));
        if (visible == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
    }

    private void lockSessionForWrite(String sessionId, String ownerId) {
        SessionEntity lockedSession = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (lockedSession == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
    }

    private void ensureSessionFileQuota(String sessionId) {
        long count = sessionFileMapper.countBySessionId(sessionId);
        if (count >= MAX_SESSION_FILES) {
            throw new DomainException(HttpStatus.CONFLICT, "session_file_quota_exceeded");
        }
    }

    @SuppressWarnings("null")
    private SessionFileEntity loadCursorEntity(
            String sessionId, String ownerId, String afterFileId) {
        SessionFileEntity cursor = sessionFileMapper.selectOne(
                new LambdaQueryWrapper<SessionFileEntity>()
                        .eq(SessionFileEntity::getId, afterFileId)
                        .eq(SessionFileEntity::getSessionId, sessionId)
                        .eq(SessionFileEntity::getOwnerId, ownerId));
        if (cursor == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "session_file_cursor_invalid");
        }
        return cursor;
    }

    private SessionFileEntity loadVisibleEntity(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = sessionFileMapper.getVisible(sessionId, ownerId, fileId);
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_file_not_found");
        }
        return entity;
    }

    private void safeDeleteOrphan(String objectKey) {
        try {
            objectStorageService.delete(objectKey);
        } catch (Exception ignored) {
        }
    }

    private static void validateDeclaredFileSize(long size) {
        if (size < 0 || size > MAX_SESSION_FILE_BYTES) {
            throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "document_file_too_large");
        }
    }

    private static long copyMultipartToTemp(MultipartFile multipartFile, Path tempFile)
            throws IOException {
        try (InputStream in = multipartFile.getInputStream()) {
            Files.copy(in, tempFile, StandardCopyOption.REPLACE_EXISTING);
        }
        long actualSize = Files.size(tempFile);
        if (actualSize > MAX_SESSION_FILE_BYTES) {
            throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "document_file_too_large");
        }
        return actualSize;
    }

    private static void validateArtifactArgs(
            String sessionId,
            String ownerId,
            String sourceCallId,
            int outputIndex,
            byte[] content) {
        if (sessionId == null
                || sessionId.isBlank()
                || ownerId == null
                || ownerId.isBlank()
                || sourceCallId == null
                || sourceCallId.isBlank()
                || outputIndex < 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_artifact_invalid");
        }
        if (content == null || content.length > MAX_SESSION_FILE_BYTES) {
            throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "document_file_too_large");
        }
    }

    private static void verifyArtifactOriginOwner(
            SessionFileEntity existing, String sessionId, String ownerId) {
        if (!sessionId.equals(existing.getSessionId())
                || !ownerId.equals(existing.getOwnerId())) {
            throw new DomainException(HttpStatus.CONFLICT, "artifact_origin_conflict");
        }
    }
}
