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
import com.athena.session.service.SessionAccessService;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class SessionFileService {

    private static final Logger log = LoggerFactory.getLogger(SessionFileService.class);

    public static final long MAX_SESSION_FILE_BYTES = 50L * 1024 * 1024;
    public static final int MAX_SESSION_FILES = 100;
    public static final int MAX_TEXT_READ_LIMIT = 64 * 1024;

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_FILENAME_LENGTH = 255;
    private static final int MAGIC_HEADER_BYTES = 16;

    private static final String FILE_ID_PREFIX = "file";
    private static final String UPLOAD_OBJECT_PREFIX = "session-files/";
    private static final String ARTIFACT_OBJECT_PREFIX = "session-artifacts/";
    private static final String UPLOAD_TEMP_PREFIX = "athena-upload-";
    private static final String UPLOAD_TEMP_SUFFIX = ".tmp";

    private static final String MIME_TEXT_PLAIN = "text/plain";
    private static final String MIME_OCTET_STREAM = "application/octet-stream";
    private static final String MIME_ZIP = "application/zip";
    private static final String MIME_TSV = "text/tab-separated-values";

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[\\x21-\\x7e]{1,128}$");
    private static final Set<String> GENERIC_MIMES = Set.of("", MIME_OCTET_STREAM, "binary/octet-stream");
    private static final Set<String> SAFE_INLINE_PREVIEW_MIMES = Set.of("image/png", "image/jpeg", "image/webp");
    private static final Set<String> SAFE_FALLBACK_TEXT_ARTIFACT_EXTENSIONS = Set.of(
            ".yaml", ".yml", ".py", ".sh", ".bash", ".js", ".mjs", ".cjs", ".sql", ".xml");

    private static final byte[] PDF_MAGIC = { '%', 'P', 'D', 'F', '-' };
    private static final byte[] PNG_MAGIC = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' };
    private static final byte[] JPEG_MAGIC = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF };
    private static final byte[] RIFF_MAGIC = { 'R', 'I', 'F', 'F' };
    private static final byte[] WEBP_MAGIC = { 'W', 'E', 'B', 'P' };

    private record TypeSpec(String canonicalMime, Set<String> acceptedMimes) {
    }

    // 收敛文件核心属性，避免在 upload/artifact 存储与实体构造间传递 6~9 个同类型位置参数
    private record FileDescriptor(
            String sessionId,
            String ownerId,
            String filename,
            String mimeType,
            long sizeBytes,
            String sha256) {
    }

    private static final Map<String, TypeSpec> TEXT_TYPES = Map.of(
            ".txt", new TypeSpec(MIME_TEXT_PLAIN, Set.of(MIME_TEXT_PLAIN)),
            ".csv", new TypeSpec("text/csv", Set.of("text/csv", MIME_TEXT_PLAIN, "application/csv")),
            ".json",
            new TypeSpec(
                    "application/json",
                    Set.of("application/json", "text/json", MIME_TEXT_PLAIN)),
            ".md", new TypeSpec("text/markdown", Set.of("text/markdown", MIME_TEXT_PLAIN)),
            ".log", new TypeSpec(MIME_TEXT_PLAIN, Set.of(MIME_TEXT_PLAIN)));

    private static final Map<String, TypeSpec> BINARY_TYPES = Map.of(
            ".xlsx",
            new TypeSpec(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    Set.of(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            MIME_ZIP)),
            ".docx",
            new TypeSpec(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    Set.of(
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            MIME_ZIP)),
            ".pptx",
            new TypeSpec(
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    Set.of(
                            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                            MIME_ZIP)),
            ".pdf", new TypeSpec("application/pdf", Set.of("application/pdf")),
            ".png", new TypeSpec("image/png", Set.of("image/png")),
            ".jpg", new TypeSpec("image/jpeg", Set.of("image/jpeg", "image/jpg")),
            ".jpeg", new TypeSpec("image/jpeg", Set.of("image/jpeg", "image/jpg")),
            ".webp", new TypeSpec("image/webp", Set.of("image/webp")));

    private static final ObjectMapper JSON_VALIDATOR = JacksonConfig.sharedJsonMapper();

    private final SessionFileMapper sessionFileMapper;
    private final SessionAccessService sessionAccessService;
    private final ObjectStorageService objectStorageService;
    private final TransactionTemplate transactionTemplate;
    private final SessionFileTextReader textReader;
    private final Clock clock;

    @Autowired
    public SessionFileService(
            SessionFileMapper sessionFileMapper,
            SessionAccessService sessionAccessService,
            ObjectStorageService objectStorageService,
            TransactionTemplate transactionTemplate,
            SessionFileTextReader textReader,
            Clock clock) {
        this.sessionFileMapper = sessionFileMapper;
        this.sessionAccessService = sessionAccessService;
        this.objectStorageService = objectStorageService;
        this.transactionTemplate = transactionTemplate;
        this.textReader = textReader;
        this.clock = clock;
    }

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
            tempFile = Files.createTempFile(UPLOAD_TEMP_PREFIX, UPLOAD_TEMP_SUFFIX);
            long actualSize = copyMultipartToTemp(multipartFile, tempFile);
            String mimeType = validateFileType(
                    tempFile, safeFilename, multipartFile.getContentType());
            String sha256 = sha256File(tempFile);
            FileDescriptor descriptor = new FileDescriptor(
                    sessionId, ownerId, safeFilename, mimeType, actualSize, sha256);
            String fingerprint = uploadFingerprint(descriptor);

            requireVisibleSession(sessionId, ownerId);
            SessionFileResponse replay = findExistingUploadOrThrow(descriptor, validKey);
            if (replay != null) {
                return replay;
            }

            return storeAndPublishUpload(tempFile, descriptor, validKey, fingerprint);
        } catch (DomainException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_upload_invalid");
        } finally {
            deleteTempQuietly(tempFile);
        }
    }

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
        FileDescriptor descriptor = new FileDescriptor(
                sessionId, ownerId, safeFilename, mimeType, content.length, sha256);
        String fileId = Ids.newId(FILE_ID_PREFIX);
        String objectKey = buildObjectKey(ARTIFACT_OBJECT_PREFIX, sha256, fileId);
        objectStorageService.putBytes(objectKey, content, mimeType);

        SessionFileEntity candidate = buildBaseEntity(fileId, SessionFileSource.ARTIFACT, descriptor, objectKey);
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

    public SessionFileListResponse list(
            String sessionId, String ownerId, String afterFileId, int limit) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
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

    public SessionFileResponse get(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        return SessionFileResponse.fromEntity(entity);
    }

    public DownloadedFileStream openDownload(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        InputStream stream = objectStorageService.getStream(entity.getObjectKey());
        return new DownloadedFileStream(SessionFileResponse.fromEntity(entity), stream);
    }

    public DownloadedFileStream openPreview(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        if (!isSafeInlinePreviewMime(entity.getMimeType())) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_preview_unsupported");
        }
        InputStream stream = objectStorageService.getStream(entity.getObjectKey());
        return new DownloadedFileStream(SessionFileResponse.fromEntity(entity), stream);
    }

    public SessionFileContentResponse readText(
            String sessionId, String ownerId, String fileId, long offset, int limitBytes) {
        if (offset < 0 || limitBytes < 1 || limitBytes > MAX_TEXT_READ_LIMIT) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "session_file_range_invalid");
        }
        SessionFileEntity entity = loadVisibleEntity(sessionId, ownerId, fileId);
        return textReader.readText(entity, offset, limitBytes);
    }

    private SessionFileResponse storeAndPublishUpload(
            Path tempFile,
            FileDescriptor descriptor,
            String validKey,
            String fingerprint)
            throws IOException {
        String fileId = Ids.newId(FILE_ID_PREFIX);
        String objectKey = buildObjectKey(UPLOAD_OBJECT_PREFIX, descriptor.sha256(), fileId);
        try (InputStream stream = Files.newInputStream(tempFile)) {
            objectStorageService.putStream(objectKey, stream, descriptor.sizeBytes(), descriptor.mimeType());
        }
        SessionFileEntity candidate = buildBaseEntity(fileId, SessionFileSource.UPLOAD, descriptor, objectKey);
        candidate.setIdempotencyKey(validKey);
        candidate.setRequestFingerprint(fingerprint);
        return publishWithOrphanCleanup(
                fileId,
                objectKey,
                () -> publishInTx(descriptor.sessionId(), descriptor.ownerId(), () -> {
                    SessionFileEntity existing = sessionFileMapper.findUploadRequest(
                            descriptor.sessionId(), descriptor.ownerId(), validKey);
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

    private SessionFileResponse findExistingUploadOrThrow(FileDescriptor descriptor, String validKey) {
        SessionFileEntity existing = sessionFileMapper.findUploadRequest(
                descriptor.sessionId(), descriptor.ownerId(), validKey);
        if (existing == null) {
            return null;
        }
        if (!descriptor.sha256().equals(existing.getContentSha256())
                || !descriptor.filename().equals(existing.getFilename())) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
        }
        return SessionFileResponse.fromEntity(existing);
    }

    private SessionFileEntity buildBaseEntity(
            String fileId,
            SessionFileSource source,
            FileDescriptor descriptor,
            String objectKey) {
        SessionFileEntity entity = new SessionFileEntity();
        entity.setId(fileId);
        entity.setSessionId(descriptor.sessionId());
        entity.setOwnerId(descriptor.ownerId());
        entity.setSource(source);
        entity.setFilename(descriptor.filename());
        entity.setMimeType(descriptor.mimeType());
        entity.setSizeBytes(descriptor.sizeBytes());
        entity.setContentSha256(descriptor.sha256());
        entity.setObjectKey(objectKey);
        entity.setExtractionStatus(FileExtractionStatus.NONE);
        entity.setCreatedAt(clock.instant());
        return entity;
    }

    private void requireVisibleSession(String sessionId, String ownerId) {
        sessionAccessService.requireVisibleSession(sessionId, ownerId);
    }

    private void lockSessionForWrite(String sessionId, String ownerId) {
        SessionEntity lockedSession = sessionAccessService.lockActiveByIdAndOwnerForUpdate(sessionId, ownerId);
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
        } catch (RuntimeException ex) {
            log.warn("清理孤儿对象失败: objectKey={}", objectKey, ex);
        }
    }

    private static String buildObjectKey(String prefix, String sha256, String fileId) {
        return prefix + sha256.substring(0, 2) + "/" + fileId;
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
        if (hasInvalidArtifactMetadata(sessionId, ownerId, sourceCallId, outputIndex)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_artifact_invalid");
        }
        if (content == null || content.length > MAX_SESSION_FILE_BYTES) {
            throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "document_file_too_large");
        }
    }

    private static boolean hasInvalidArtifactMetadata(
            String sessionId, String ownerId, String sourceCallId, int outputIndex) {
        return isBlank(sessionId) || isBlank(ownerId) || isBlank(sourceCallId) || outputIndex < 0;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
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

    private static String sanitizeFilename(String rawFilename) {
        if (rawFilename == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_name_invalid");
        }
        String normalized = Normalizer.normalize(rawFilename.replace('\\', '/'), Normalizer.Form.NFC);
        int lastSlash = normalized.lastIndexOf('/');
        String base = (lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized).trim();
        if (isInvalidBaseFilename(base)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_name_invalid");
        }
        return base;
    }

    private static boolean isInvalidBaseFilename(String base) {
        return base.isEmpty()
                || ".".equals(base)
                || "..".equals(base)
                || base.length() > MAX_FILENAME_LENGTH
                || CommonUtils.containsControlChar(base);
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
            try (InputStream in = Files.newInputStream(path)) {
                validateOfficeZip(in, officeMarker);
            }
            return binarySpec.canonicalMime();
        }

        byte[] header = new byte[MAGIC_HEADER_BYTES];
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

    private static String sha256File(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return Hashes.sha256Hex(in);
        }
    }

    private static String uploadFingerprint(FileDescriptor descriptor) {
        String payload = descriptor.sessionId()
                + "\n" + descriptor.ownerId()
                + "\n" + descriptor.filename()
                + "\n" + descriptor.mimeType()
                + "\n" + descriptor.sizeBytes()
                + "\n" + descriptor.sha256();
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
        if (!matchesMagicBytes(ext, content, Math.min(content.length, MAGIC_HEADER_BYTES))) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }

    private static void deleteTempQuietly(Path tempFile) {
        if (tempFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException ex) {
            log.warn("清理上传临时文件失败: path={}", tempFile, ex);
        }
    }

    private static String deriveSafeFallbackArtifactMime(String ext, byte[] content) {
        if (".zip".equals(ext)) {
            return MIME_ZIP;
        }
        if (".tsv".equals(ext)) {
            return isValidUtf8(content) ? MIME_TSV : MIME_OCTET_STREAM;
        }
        if (SAFE_FALLBACK_TEXT_ARTIFACT_EXTENSIONS.contains(ext)) {
            return isValidUtf8(content) ? MIME_TEXT_PLAIN : MIME_OCTET_STREAM;
        }
        return MIME_OCTET_STREAM;
    }

    private static boolean isValidUtf8(byte[] bytes) {
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            validateUtf8Stream(in);
            return true;
        } catch (IOException ex) {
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
        } catch (IOException ex) {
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
        boolean found = false;
        try (ZipInputStream zipStream = new ZipInputStream(rawStream)) {
            ZipEntry entry;
            while ((entry = zipStream.getNextEntry()) != null) {
                String normalized = ArchivePaths.validateMemberPath(entry.getName(), entry.isDirectory());
                if (requiredMarker.equals(normalized)) {
                    found = true;
                }
            }
        } catch (IOException | DomainException | IllegalArgumentException ex) {
            // ArchivePaths.validateMemberPath 会抛出 skill_zip_path_invalid，此处按会话文件契约统一映射为内容不匹配
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
        if (!found) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }
}
