package com.athena.file.service;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.springframework.http.HttpStatus;

/**
 * 会话文件名称、幂等键、MIME、内容魔数、Office 压缩包与严格 UTF-8 分片校验工具。
 */
final class SessionFileValidator {

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[\\x21-\\x7e]{1,128}$");
    private static final Pattern CONTROL_PATTERN = Pattern.compile("[\\x00-\\x1f\\x7f]");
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

    record DecodedUtf8Prefix(String content, int byteLength) {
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

    private SessionFileValidator() {
    }

    static boolean isSafeInlinePreviewMime(String mimeType) {
        return mimeType != null && SAFE_INLINE_PREVIEW_MIMES.contains(mimeType);
    }

    static boolean isTextExtension(String ext) {
        return TEXT_TYPES.containsKey(ext);
    }

    static boolean isExtractableExtension(String ext) {
        return EXTRACTABLE_EXTENSIONS.contains(ext);
    }

    static String sanitizeFilename(String rawFilename) {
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
                || CONTROL_PATTERN.matcher(base).find()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_name_invalid");
        }
        return base;
    }

    static String validateIdempotencyKey(String key) {
        if (key == null || !IDEMPOTENCY_KEY_PATTERN.matcher(key).matches()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "file_idempotency_key_invalid");
        }
        return key;
    }

    static String validateFileType(Path path, String filename, String declaredMime)
            throws IOException {
        String ext = extensionOf(filename);
        TypeSpec textSpec = TEXT_TYPES.get(ext);
        if (textSpec != null) {
            validateDeclaredMime(declaredMime, textSpec.acceptedMimes());
            validateTextBytes(ext, Files.readAllBytes(path));
            return textSpec.canonicalMime();
        }

        TypeSpec binarySpec = BINARY_TYPES.get(ext);
        if (binarySpec == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_type_unsupported");
        }
        validateDeclaredMime(declaredMime, binarySpec.acceptedMimes());

        String officeMarker = officeMarkerForExtension(ext);
        if (officeMarker != null) {
            validateOfficeZip(path, officeMarker);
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

    static String validateArtifactMimeType(String filename, byte[] content) {
        String ext = extensionOf(filename);
        TypeSpec textSpec = TEXT_TYPES.get(ext);
        if (textSpec != null) {
            validateTextBytes(ext, content);
            return textSpec.canonicalMime();
        }

        TypeSpec binarySpec = BINARY_TYPES.get(ext);
        if (binarySpec != null) {
            validateArtifactBinary(ext, content);
            return binarySpec.canonicalMime();
        }

        return deriveSafeFallbackArtifactMime(ext, content);
    }

    static DecodedUtf8Prefix decodeUtf8Slice(byte[] chunk) {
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

    static String sha256File(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return Hashes.sha256Hex(in);
        }
    }

    static String uploadFingerprint(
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

    static String extensionOf(String filename) {
        int idx = filename.lastIndexOf('.');
        return idx >= 0 ? filename.substring(idx).toLowerCase(Locale.ROOT) : "";
    }

    private static void validateArtifactBinary(String ext, byte[] content) {
        String officeMarker = officeMarkerForExtension(ext);
        if (officeMarker != null) {
            validateOfficeZipBytes(content, ext, officeMarker);
            return;
        }
        if (!matchesMagicBytes(ext, content, Math.min(content.length, 16))) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }

    private static void validateOfficeZipBytes(byte[] content, String ext, String officeMarker) {
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("athena-artifact-", ext);
            Files.write(tempFile, content);
            validateOfficeZip(tempFile, officeMarker);
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        } finally {
            deleteTempQuietly(tempFile);
        }
    }

    static void deleteTempQuietly(Path tempFile) {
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
        try {
            decodeStrictUtf8(bytes, bytes.length);
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static void validateTextBytes(String ext, byte[] allBytes) {
        try {
            String text = decodeStrictUtf8(allBytes, allBytes.length);
            if (".json".equals(ext)) {
                JSON_VALIDATOR.readTree(text);
            }
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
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

    private static void validateOfficeZip(Path path, String requiredMarker) {
        try (ZipFile zipFile = new ZipFile(path.toFile())) {
            boolean found = false;
            var entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (isUnsafeZipEntryName(name)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
                }
                if (requiredMarker.equals(name)) {
                    found = true;
                }
            }
            if (!found) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "file_content_mismatch");
        }
    }

    private static boolean isUnsafeZipEntryName(String name) {
        return name.startsWith("/")
                || name.contains("\\")
                || Arrays.asList(name.split("/")).contains("..");
    }

    private static String decodeStrictUtf8(byte[] bytes, int length)
            throws CharacterCodingException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer cb = decoder.decode(ByteBuffer.wrap(bytes, 0, length));
        return cb.toString();
    }
}
