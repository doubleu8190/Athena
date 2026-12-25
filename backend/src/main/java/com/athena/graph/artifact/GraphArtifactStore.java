package com.athena.graph.artifact;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.graph.checkpoint.entity.GraphArtifactEntity;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.storage.ObjectStorageService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class GraphArtifactStore {

    public static final int DEFAULT_OFFLOAD_THRESHOLD_BYTES = 4096;
    public static final int DEFAULT_INLINE_MAX_BYTES = 65536;
    public static final int DEFAULT_SUMMARY_MAX_CHARS = 240;

    private final GraphArtifactMapper artifactMapper;
    private final ObjectStorageService objectStorageService;
    private final int inlineMaxBytes;

    @Autowired
    public GraphArtifactStore(
            GraphArtifactMapper artifactMapper,
            @Nullable ObjectStorageService objectStorageService) {
        this(artifactMapper, objectStorageService, DEFAULT_INLINE_MAX_BYTES);
    }

    public GraphArtifactStore(
            GraphArtifactMapper artifactMapper,
            @Nullable ObjectStorageService objectStorageService,
            int inlineMaxBytes) {
        this.artifactMapper = artifactMapper;
        this.objectStorageService = objectStorageService;
        this.inlineMaxBytes = Math.max(256, inlineMaxBytes);
    }

    public ArtifactRef storeText(
            String threadId, String content, String mimeType, int summaryMaxChars) {
        String safeContent = content == null ? "" : content;
        String safeMime = mimeType == null || mimeType.isBlank() ? "text/plain" : mimeType;
        byte[] bytes = safeContent.getBytes(StandardCharsets.UTF_8);
        String sha256 = Hashes.sha256Hex(bytes);
        String summary = buildSummary(safeContent, summaryMaxChars);

        GraphArtifactEntity existing = artifactMapper.selectByThreadAndSha256(threadId, sha256);
        if (existing != null) {
            return new ArtifactRef(
                    existing.getId(),
                    summary,
                    existing.getByteSize(),
                    existing.getContentSha256(),
                    existing.getMimeType());
        }

        GraphArtifactEntity entity = new GraphArtifactEntity();
        entity.setId(Ids.newId("art"));
        entity.setThreadId(threadId);
        entity.setContentSha256(sha256);
        entity.setMimeType(safeMime);
        entity.setByteSize((long) bytes.length);
        entity.setCreatedAt(Instant.now());

        if (bytes.length > inlineMaxBytes && objectStorageService != null) {
            String objectKey = "graph-artifacts/" + threadId + "/" + sha256;
            objectStorageService.putBytes(objectKey, bytes, safeMime);
            entity.setObjectKey(objectKey);
        } else {
            entity.setInlineText(safeContent);
        }

        try {
            artifactMapper.insert(entity);
            return new ArtifactRef(entity.getId(), summary, bytes.length, sha256, safeMime);
        } catch (DuplicateKeyException e) {
            GraphArtifactEntity raced = artifactMapper.selectByThreadAndSha256(threadId, sha256);
            if (raced == null) {
                throw e;
            }
            return new ArtifactRef(
                    raced.getId(),
                    summary,
                    raced.getByteSize(),
                    raced.getContentSha256(),
                    raced.getMimeType());
        }
    }

    public Optional<String> readText(String threadId, String artifactId) {
        GraphArtifactEntity entity = artifactMapper.selectByThreadAndId(threadId, artifactId);
        if (entity == null) {
            return Optional.empty();
        }
        if (entity.getInlineText() != null) {
            return Optional.of(entity.getInlineText());
        }
        if (entity.getObjectKey() == null || objectStorageService == null) {
            return Optional.empty();
        }
        try (InputStream stream = objectStorageService.getStream(entity.getObjectKey())) {
            return Optional.of(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read artifact object " + artifactId, e);
        }
    }

    private String buildSummary(String content, int maxChars) {
        int limit = Math.max(16, maxChars);
        String compact = content.replaceAll("\\s+", " ").trim();
        if (compact.length() <= limit) {
            return compact;
        }
        return compact.substring(0, limit) + "...";
    }
}
