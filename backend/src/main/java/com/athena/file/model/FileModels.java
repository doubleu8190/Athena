package com.athena.file.model;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;

/**
 * 会话文件 HTTP DTO 与流式下载模型。
 */
public final class FileModels {

    private FileModels() {}

    public record SessionFileResponse(
            String id,
            String sessionId,
            SessionFileSource source,
            String filename,
            String label,
            String mimeType,
            long sizeBytes,
            FileExtractionStatus extractionStatus,
            Long extractedTextBytes,
            String extractionErrorCode,
            Instant createdAt) {

        public static SessionFileResponse fromEntity(SessionFileEntity entity) {
            return new SessionFileResponse(
                    entity.getId(),
                    entity.getSessionId(),
                    entity.getSource(),
                    entity.getFilename(),
                    entity.getLabel(),
                    entity.getMimeType(),
                    entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L,
                    entity.getExtractionStatus(),
                    entity.getExtractedTextBytes(),
                    entity.getExtractionErrorCode(),
                    entity.getCreatedAt());
        }
    }

    public record SessionFileListResponse(
            List<SessionFileResponse> items, String nextAfterFileId) {}

    public record SessionFileContentResponse(
            SessionFileResponse file,
            String sourceKind,
            long offset,
            long nextOffset,
            String content,
            boolean eof,
            boolean truncated) {}

    public record DownloadedFileStream(SessionFileResponse file, InputStream stream) {}
}
