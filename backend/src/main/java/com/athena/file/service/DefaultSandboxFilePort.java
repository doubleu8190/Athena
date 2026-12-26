package com.athena.file.service;

import com.athena.common.file.SandboxFilePort;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.SessionFileResponse;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class DefaultSandboxFilePort implements SandboxFilePort {

    private final SessionFileMapper sessionFileMapper;
    private final SessionFileService sessionFileService;

    @Autowired
    public DefaultSandboxFilePort(
            SessionFileMapper sessionFileMapper,
            SessionFileService sessionFileService) {
        this.sessionFileMapper = sessionFileMapper;
        this.sessionFileService = sessionFileService;
    }

    @Override
    public Optional<VisibleFile> findVisibleFile(String sessionId, String ownerId, String fileId) {
        SessionFileEntity entity = sessionFileMapper.getVisible(sessionId, ownerId, fileId);
        if (entity == null) {
            return Optional.empty();
        }
        return Optional.of(new VisibleFile(
                entity.getId(),
                entity.getFilename(),
                entity.getObjectKey(),
                entity.getSizeBytes()));
    }

    @Override
    public SavedArtifact saveArtifact(
            String sessionId,
            String ownerId,
            String toolCallRecordId,
            int index,
            String filename,
            byte[] content) {
        SessionFileResponse saved = sessionFileService.saveArtifact(
                sessionId, ownerId, toolCallRecordId, index, filename, content);
        return new SavedArtifact(saved.id(), saved.filename(), saved.mimeType(), saved.sizeBytes());
    }
}
