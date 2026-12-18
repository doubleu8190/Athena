package com.athena.file.service;

import com.athena.common.ArchivePaths;
import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.DownloadedFileStream;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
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

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[\\x21-\\x7e]{1,128}$");
    private static final Set<String> GENERIC_MIMES = Set.of("", "application/octet-stream", "binary/octet-stream");
    private static final Set<String> SAFE_INLINE_PREVIEW_MIMES = Set.of("image/png", "image/jpeg", "image/webp");
    private static final Set<String> EXTRACTABLE_EXTENSIONS = Set.of(".pdf", ".docx", ".xlsx", ".pptx");
    private static final Set<String> SAFE_FALLBACK_TEXT_ARTIFACT_EXTENSIONS = Set.of(".yaml", ".yml", ".py", ".sh",
            ".bash", ".js", ".mjs", ".cjs", ".sql", ".xml");

    private static final byte[] PDF_MAGIC = { '%', 'P', 'D', 'F', '-' };
    private static final byte[] PNG_MAGIC = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' };
    private static final byte[] JPEG_MAGIC = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF };
    private static final byte[] RIFF_MAGIC = { 'R', 'I', 'F', 'F' };
    private static final byte[] WEBP_MAGIC = { 'W', 'E', 'B', 'P' };

    private record TypeSpec(String canonicalMime, Set<String> acceptedMimes) {
    }

    private record DecodedUtf8Prefix(String content, int byteLength) {
    }

    private static final Map<String, TypeSpec> TEXT_TYPES = Map.of(
            ".txt", new TypeSpec("text/plain", Set.of("text/plain")),
            ".csv", new TypeSpec("text/csv", Set.of("text/csv", "text/plain", "application/csv")),
            ".json",
            new TypeSpec(
                    "application/json",
                    Set.of("application/json", "text/json", "text/plain")),
            ".md", new TypeSpec("text/markdown", Set.of("text/markdown", "text/plain")),
            ".log", new TypeSpec("text/plain", Set.of("text/plain")));

    private static final Map<String, TypeSpec> BINARY_TYPES = Map.of(
            ".xlsx",
            new TypeSpec(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    Set.of(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "application/zip")),
            ".docx",
            new TypeSpec(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    Set.of(
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            "application/zip")),
            ".pptx",
            new TypeSpec(
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    Set.of(
                            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                            "application/zip")),
            ".pdf", new TypeSpec("application/pdf", Set.of("application/pdf")),
            ".png", new TypeSpec("image/png", Set.of("image/png")),
            ".jpg", new TypeSpec("image/jpeg", Set.of("image/jpeg", "image/jpg")),
            ".jpeg", new TypeSpec("image/jpeg", Set.of("image/jpeg", "image/jpg")),
            ".webp", new TypeSpec("image/webp", Set.of("image/webp")));

    private static final ObjectMapper JSON_VALIDATOR = JacksonConfig.sharedJsonMapper();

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
        String validKey = validateIdempotencyKey(idempotencyKey);
        if (multipartFile == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_upload_invalid");
        }
        String safeFilename = sanitizeFilename(multipartFile.getOriginalFilename());
        validateDeclaredFileSize(multipartFile.getSize());

        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("athena-upload-", ".tmp");
            long actualSize = copyMultipartToTemp(multipartFile, tempFile);
            String mimeType = validateFileType(
                    tempFile, safeFilename, multipartFile.getContentType());
            String sha256 = sha256File(tempFile);
            String fingerprint = uploadFingerprint(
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
            deleteTempQuietly(tempFile);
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
        String safeFilename = sanitizeFilename(rawFilename);
        requireVisibleSession(sessionId, ownerId);

        SessionFileEntity existingBefore = sessionFileMapper.findByArtifactOrigin(sourceCallId, outputIndex);
        if (existingBefore != null) {
            verifyArtifactOriginOwner(existingBefore, sessionId, ownerId);
            return SessionFileResponse.fromEntity(existingBefore);
        }

        String mimeType = validateArtifactMimeType(safeFilename, content);
        String sha256 = Hashes.sha256Hex(content);
        String fileId = Ids.newId("file");
        String objectKey = "session-artifacts/" + sha256.substring(0, 2) + "/" + fileId;
        objectStorageService.putBytes(objectKey, content, mimeType);
        SessionFileEntity candidate = buildBaseEntity(
                fileId,
                sessionId,
                ownerId,
                SessionFileSource.ARTIFACT,
                safeFilename,
                mimeType,
                content.length,
                sha256,
                objectKey);
        candidate.setSourceToolCallId(sourceCallId);
        candidate.setOutputIndex(outputIndex);
        return publishWithOrphanCleanup(
                fileId,
                objectKey,
                () -> publishInTx(sessionId, ownerId, () -> {
                    SessionFileEntity existing = sessionFileMapper.findByArtifactOrigin(sourceCallId, outputIndex);
                    if (existing != null) {
                        verifyArtifactOriginOwner(existing, sessionId, ownerId);
                    }
                    return existing;
                }, candidate),
                "publish_artifact_returned_null");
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
        if (!isSafeInlinePreviewMime(entity.getMimeType())) {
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
        String ext = extensionOf(entity.getFilename());
        SessionFileResponse fileDto = SessionFileResponse.fromEntity(entity);

        if (isTextExtension(ext)) {
            long totalBytes = entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L;
            return readUtf8Slice(
                    fileDto, entity.getObjectKey(), totalBytes, offset, limitBytes, "raw_text");
        }
        if (isExtractableExtension(ext)) {
            return readExtractedDocument(entity, fileDto, offset, limitBytes);
        }
        throw new DomainException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_not_text");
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
        SessionFileEntity candidate = buildBaseEntity(
                fileId,
                sessionId,
                ownerId,
                SessionFileSource.UPLOAD,
                safeFilename,
                mimeType,
                actualSize,
                sha256,
                objectKey);
        candidate.setIdempotencyKey(validKey);
        candidate.setRequestFingerprint(fingerprint);
        return publishWithOrphanCleanup(
                fileId,
                objectKey,
                () -> publishInTx(sessionId, ownerId, () -> {
                    SessionFileEntity existing = sessionFileMapper.findUploadRequest(sessionId, ownerId, validKey);
                    if (existing != null && !fingerprint.equals(existing.getRequestFingerprint())) {
                        throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
                    }
                    return existing;
                }, candidate),
                "publish_upload_returned_null");
    }

    private SessionFileResponse publishWithOrphanCleanup(
            String fileId,
            String objectKey,
            Supplier<SessionFileEntity> publishAction,
            String nullResultError) {
        try {
            SessionFileEntity published = transactionTemplate.execute(status -> publishAction.get());
            if (published == null) {
                throw new IllegalStateException(nullResultError);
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

    private SessionFileEntity publishInTx(
            String sessionId,
            String ownerId,
            Supplier<SessionFileEntity> existingFinder,
            SessionFileEntity candidate) {
        lockSessionForWrite(sessionId, ownerId);
        SessionFileEntity existing = existingFinder.get();
        if (existing != null) {
            return existing;
        }
        ensureSessionFileQuota(sessionId);
        sessionFileMapper.insert(candidate);
        return candidate;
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
        DecodedUtf8Prefix decoded = decodeUtf8Slice(chunk);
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
        entity.setMimeType(mimeType);
        entity.setSizeBytes(sizeBytes);
        entity.setContentSha256(sha256);
        entity.setObjectKey(objectKey);
        entity.setExtractionStatus(FileExtractionStatus.NONE);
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

    private static boolean isSafeInlinePreviewMime(String mimeType) {
        return mimeType != null && SAFE_INLINE_PREVIEW_MIMES.contains(mimeType);
    }

    private static boolean isTextExtension(String ext) {
        return TEXT_TYPES.containsKey(ext);
    }

    private static boolean isExtractableExtension(String ext) {
        return EXTRACTABLE_EXTENSIONS.contains(ext);
    }

    private static String sanitizeFilename(String rawFilename) {
        if (rawFilename == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_name_invalid");
        }
        String normalized = Normalizer.normalize(rawFilename.replace('\\', '/'), Normalizer.Form.NFC);
        int lastSlash = normalized.lastIndexOf('/');
        String base = (lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized).trim();
        if (base.isEmpty()
                || ".".equals(base)
                || "..".equals(base)
                || base.length() > 255
                || CommonUtils.containsControlChar(base)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_name_invalid");
        }
        return base;
    }

    private static String validateIdempotencyKey(String key) {
        if (key == null || !IDEMPOTENCY_KEY_PATTERN.matcher(key).matches()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "file_idempotency_key_invalid");
        }
        return key;
    }

    private static String validateFileType(Path path, String filename, String declaredMime)
            throws IOException {
        String ext = extensionOf(filename);
        TypeSpec textSpec = TEXT_TYPES.get(ext);
        if (textSpec != null) {
            validateDeclaredMime(declaredMime, textSpec.acceptedMimes());
            try (InputStream in = Files.newInputStream(path)) {
                validateText(in, ext);
            }
            return textSpec.canonicalMime();
        }

        TypeSpec binarySpec = BINARY_TYPES.get(ext);
        if (binarySpec == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_type_unsupported");
        }
        validateDeclaredMime(declaredMime, binarySpec.acceptedMimes());

        String officeMarker = officeMarkerForExtension(ext);
        if (officeMarker != null) {
            validateOfficeZip(Files.newInputStream(path), officeMarker);
            return binarySpec.canonicalMime();
        }

        byte[] header = new byte[16];
        int read;
        try (InputStream in = Files.newInputStream(path)) {
            read = in.read(header);
        }
        if (!matchesMagicBytes(ext, header, read)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
        return binarySpec.canonicalMime();
    }

    private static String validateArtifactMimeType(String filename, byte[] content) {
        String ext = extensionOf(filename);
        TypeSpec textSpec = TEXT_TYPES.get(ext);
        if (textSpec != null) {
            validateText(new ByteArrayInputStream(content), ext);
            return textSpec.canonicalMime();
        }

        TypeSpec binarySpec = BINARY_TYPES.get(ext);
        if (binarySpec != null) {
            validateArtifactBinary(ext, content);
            return binarySpec.canonicalMime();
        }

        return deriveSafeFallbackArtifactMime(ext, content);
    }

    private static DecodedUtf8Prefix decodeUtf8Slice(byte[] chunk) {
        if (chunk.length > 0 && (chunk[0] & 0xC0) == 0x80) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_offset_invalid");
        }
        int validLen = chunk.length;
        while (validLen > 0) {
            try {
                return new DecodedUtf8Prefix(decodeStrictUtf8(chunk, validLen), validLen);
            } catch (CharacterCodingException e) {
                // 仅当末尾可能截断多字节 UTF-8 序列时回退最多 3 字节
                if (chunk.length - validLen >= 3) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "file_content_not_text");
                }
                validLen--;
            }
        }
        if (chunk.length > 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_range_too_small");
        }
        return new DecodedUtf8Prefix("", 0);
    }

    private static String sha256File(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return Hashes.sha256Hex(in);
        }
    }

    private static String uploadFingerprint(
            String sessionId,
            String ownerId,
            String filename,
            String mimeType,
            long sizeBytes,
            String sha256) {
        String payload = sessionId + "\n" + ownerId + "\n" + filename + "\n" + mimeType + "\n"
                + sizeBytes + "\n" + sha256;
        return Hashes.sha256Hex(payload);
    }

    private static String extensionOf(String filename) {
        int idx = filename.lastIndexOf('.');
        return idx >= 0 ? filename.substring(idx).toLowerCase(Locale.ROOT) : "";
    }

    private static void validateArtifactBinary(String ext, byte[] content) {
        String officeMarker = officeMarkerForExtension(ext);
        if (officeMarker != null) {
            validateOfficeZip(new ByteArrayInputStream(content), officeMarker);
            return;
        }
        if (!matchesMagicBytes(ext, content, Math.min(content.length, 16))) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }

    private static void deleteTempQuietly(Path tempFile) {
        if (tempFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException ignored) {
        }
    }

    private static String deriveSafeFallbackArtifactMime(String ext, byte[] content) {
        if (".zip".equals(ext)) {
            return "application/zip";
        }
        if (".tsv".equals(ext)) {
            return isValidUtf8(content)
                    ? "text/tab-separated-values"
                    : "application/octet-stream";
        }
        if (SAFE_FALLBACK_TEXT_ARTIFACT_EXTENSIONS.contains(ext)) {
            return isValidUtf8(content) ? "text/plain" : "application/octet-stream";
        }
        return "application/octet-stream";
    }

    private static boolean isValidUtf8(byte[] bytes) {
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            validateUtf8Stream(in);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void validateText(InputStream in, String ext) {
        try {
            if (".json".equals(ext)) {
                validateJsonStream(in);
            } else {
                validateUtf8Stream(in);
            }
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }

    private static void validateUtf8Stream(InputStream in) throws IOException {
        try (Reader reader = new InputStreamReader(in, strictUtf8Decoder())) {
            reader.transferTo(Writer.nullWriter());
        }
    }

    private static void validateJsonStream(InputStream in) throws IOException {
        try (Reader reader = new InputStreamReader(in, strictUtf8Decoder());
                JsonParser parser = JSON_VALIDATOR.getFactory().createParser(reader)) {
            if (parser.nextToken() == null) {
                throw new JsonParseException(parser, "json_document_empty");
            }
            parser.skipChildren();
            if (parser.nextToken() != null) {
                throw new JsonParseException(parser, "json_document_trailing_tokens");
            }
        }
    }

    private static CharsetDecoder strictUtf8Decoder() {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
    }

    private static String officeMarkerForExtension(String ext) {
        return switch (ext) {
            case ".xlsx" -> "xl/workbook.xml";
            case ".docx" -> "word/document.xml";
            case ".pptx" -> "ppt/presentation.xml";
            default -> null;
        };
    }

    private static boolean matchesMagicBytes(String ext, byte[] header, int read) {
        return switch (ext) {
            case ".pdf" -> matchesAt(header, read, 0, PDF_MAGIC);
            case ".png" -> matchesAt(header, read, 0, PNG_MAGIC);
            case ".jpg", ".jpeg" -> matchesAt(header, read, 0, JPEG_MAGIC);
            case ".webp" -> matchesAt(header, read, 0, RIFF_MAGIC)
                    && matchesAt(header, read, 8, WEBP_MAGIC);
            default -> false;
        };
    }

    private static boolean matchesAt(byte[] data, int read, int offset, byte[] expected) {
        if (read < offset + expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (data[offset + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private static void validateDeclaredMime(String declaredMime, Set<String> accepted) {
        if (declaredMime == null) {
            return;
        }
        String normalized = declaredMime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (GENERIC_MIMES.contains(normalized) || accepted.contains(normalized)) {
            return;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_mime_mismatch");
    }

    private static void validateOfficeZip(InputStream rawStream, String requiredMarker) {
        try (ZipInputStream zis = new ZipInputStream(rawStream)) {
            boolean found = false;
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String normalized = ArchivePaths.validateMemberPath(entry.getName(), entry.isDirectory());
                if (requiredMarker.equals(normalized)) {
                    found = true;
                }
            }
            if (!found) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
            }
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }

    private static String decodeStrictUtf8(byte[] bytes, int length)
            throws CharacterCodingException {
        CharBuffer cb = strictUtf8Decoder().decode(ByteBuffer.wrap(bytes, 0, length));
        return cb.toString();
    }
}
