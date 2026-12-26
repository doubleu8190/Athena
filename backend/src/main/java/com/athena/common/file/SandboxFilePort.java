package com.athena.common.file;

import java.util.Optional;

public interface SandboxFilePort {

    Optional<VisibleFile> findVisibleFile(String sessionId, String ownerId, String fileId);

    SavedArtifact saveArtifact(
            String sessionId,
            String ownerId,
            String toolCallRecordId,
            int index,
            String filename,
            byte[] content);

    record VisibleFile(String id, String filename, String objectKey, Long sizeBytes) {
    }

    record SavedArtifact(String id, String filename, String mimeType, long sizeBytes) {
    }
}
