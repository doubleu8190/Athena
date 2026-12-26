package com.athena.file.service;

import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class SessionFileTextReader {

    public static final int MAX_TEXT_READ_LIMIT = 64 * 1024;
    private static final Set<String> TEXT_EXTENSIONS = Set.of(".txt", ".csv", ".json", ".md", ".log");
    private static final Set<String> EXTRACTABLE_EXTENSIONS = Set.of(".pdf", ".docx", ".xlsx", ".pptx");

    private record DecodedUtf8Prefix(String content, int byteLength) {
    }

    private final ObjectStorageService objectStorageService;

    @Autowired
    public SessionFileTextReader(ObjectStorageService objectStorageService) {
        this.objectStorageService = objectStorageService;
    }

    public SessionFileContentResponse readText(
            SessionFileEntity entity, long offset, int limitBytes) {
        if (offset < 0 || limitBytes < 1 || limitBytes > MAX_TEXT_READ_LIMIT) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "session_file_range_invalid");
        }
        String ext = extensionOf(entity.getFilename());
        SessionFileResponse fileDto = SessionFileResponse.fromEntity(entity);

        if (TEXT_EXTENSIONS.contains(ext)) {
            long totalBytes = entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L;
            return readUtf8Slice(fileDto, entity.getObjectKey(), totalBytes, offset, limitBytes, "raw_text");
        }
        if (EXTRACTABLE_EXTENSIONS.contains(ext)) {
            return readExtractedDocument(entity, fileDto, offset, limitBytes);
        }
        throw new DomainException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_not_text");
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

    private static String decodeStrictUtf8(byte[] bytes, int length) throws CharacterCodingException {
        CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString();
    }

    private static String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot).toLowerCase(java.util.Locale.ROOT) : "";
    }
}
