package com.athena.sandbox;

import com.athena.common.CommonUtils;
import com.athena.config.properties.SandboxProperties;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 沙盒工作区文件服务：负责实时鉴权装载输入文件至沙盒 /workspace/inputs，并将 /workspace/outputs 产物持久化为会话文件。
 */
@Service
public class SandboxWorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(SandboxWorkspaceService.class);

    private final SessionFileMapper sessionFileMapper;
    private final ObjectStorageService objectStorageService;
    private final SessionFileService sessionFileService;
    private final SandboxProperties sandboxProperties;

    @Autowired
    public SandboxWorkspaceService(
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            SessionFileService sessionFileService,
            SandboxProperties sandboxProperties) {
        this.sessionFileMapper = sessionFileMapper;
        this.objectStorageService = objectStorageService;
        this.sessionFileService = sessionFileService;
        this.sandboxProperties = Objects.requireNonNull(sandboxProperties, "sandboxProperties must not be null");
    }

    /**
     * 按实时会话归属权加载并校验待挂载到沙盒 /workspace/inputs 的输入文件集合。
     */
    public List<SandboxInputFile> loadInputFiles(
            String sessionId, String ownerId, List<String> inputFileIds) {
        if (CommonUtils.isBlank(sessionId) || CommonUtils.isBlank(ownerId)) {
            return List.of();
        }
        Set<String> uniqueIds = normalizeUniqueIds(inputFileIds);
        if (uniqueIds.isEmpty()) {
            return List.of();
        }

        long maxTotalBytes = sandboxProperties.getMaxInputTotalBytes();
        long totalRead = 0L;
        List<SandboxInputFile> loaded = new ArrayList<>(uniqueIds.size());
        Set<String> allocatedLower = new HashSet<>();
        Map<String, Integer> nextSuffix = new LinkedHashMap<>();

        for (String fileId : uniqueIds) {
            SandboxInputFile loadedFile = loadSingleInputFile(
                    sessionId,
                    ownerId,
                    fileId,
                    totalRead,
                    maxTotalBytes,
                    allocatedLower,
                    nextSuffix);
            totalRead += loadedFile.content().length;
            loaded.add(loadedFile);
        }
        return List.copyOf(loaded);
    }

    /**
     * 将沙盒输出的产物文件持久化到 session_files（source='artifact'），单个产物异常时不阻断主流程。
     */
    public List<SavedArtifactInfo> persistArtifacts(
            String sessionId,
            String ownerId,
            String toolCallRecordId,
            List<SandboxArtifactFile> artifacts) {
        if (artifacts == null
                || artifacts.isEmpty()
                || CommonUtils.isBlank(sessionId)
                || CommonUtils.isBlank(ownerId)
                || CommonUtils.isBlank(toolCallRecordId)) {
            return List.of();
        }
        int maxFiles = sandboxProperties.getMaxArtifacts();
        long maxFileBytes = sandboxProperties.getMaxArtifactBytes();
        long maxTotalBytes = sandboxProperties.getMaxArtifactsTotalBytes();

        List<SavedArtifactInfo> saved = new ArrayList<>();
        long totalPersistedBytes = 0L;
        int count = Math.min(artifacts.size(), maxFiles);
        for (int i = 0; i < count; i++) {
            SandboxArtifactFile artifact = artifacts.get(i);
            if (!isEligibleArtifact(artifact, totalPersistedBytes, maxFileBytes, maxTotalBytes, toolCallRecordId)) {
                continue;
            }
            SavedArtifactInfo info = persistSingleArtifact(sessionId, ownerId, toolCallRecordId, i, artifact);
            if (info != null) {
                totalPersistedBytes += artifact.content().length;
                saved.add(info);
            }
        }
        return List.copyOf(saved);
    }

    private SandboxInputFile loadSingleInputFile(
            String sessionId,
            String ownerId,
            String fileId,
            long totalRead,
            long maxTotalBytes,
            Set<String> allocatedLower,
            Map<String, Integer> nextSuffix) {
        SessionFileEntity entity = sessionFileMapper.getVisible(sessionId, ownerId, fileId);
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_file_not_found");
        }
        long declaredSize = entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L;
        if (declaredSize < 0 || totalRead + declaredSize > maxTotalBytes) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_input_files_too_large");
        }
        byte[] content = readBoundedStream(entity.getObjectKey(), maxTotalBytes - totalRead);
        String safeName = dedupeFilename(
                sanitizeFlatFilename(entity.getFilename()), allocatedLower, nextSuffix);
        return new SandboxInputFile(safeName, content);
    }

    private boolean isEligibleArtifact(
            SandboxArtifactFile artifact,
            long totalPersistedBytes,
            long maxFileBytes,
            long maxTotalBytes,
            String toolCallRecordId) {
        if (artifact == null || artifact.content() == null || artifact.filename() == null) {
            return false;
        }
        if (artifact.content().length > maxFileBytes
                || totalPersistedBytes + artifact.content().length > maxTotalBytes) {
            log.warn(
                    "sandbox_artifact_skipped_too_large tool_call_id={} filename={} size={}",
                    toolCallRecordId,
                    artifact.filename(),
                    artifact.content().length);
            return false;
        }
        return true;
    }

    private SavedArtifactInfo persistSingleArtifact(
            String sessionId,
            String ownerId,
            String toolCallRecordId,
            int index,
            SandboxArtifactFile artifact) {
        try {
            SessionFileResponse res = sessionFileService.saveArtifact(
                    sessionId,
                    ownerId,
                    toolCallRecordId,
                    index,
                    artifact.filename(),
                    artifact.content());
            return new SavedArtifactInfo(
                    res.id(), res.filename(), res.mimeType(), res.sizeBytes(), index);
        } catch (Exception e) {
            log.warn(
                    "sandbox_artifact_persist_failed tool_call_id={} index={} filename={}",
                    toolCallRecordId,
                    index,
                    artifact.filename(),
                    e);
            return null;
        }
    }

    private static Set<String> normalizeUniqueIds(List<String> inputFileIds) {
        if (inputFileIds == null || inputFileIds.isEmpty()) {
            return Set.of();
        }
        Set<String> uniqueIds = new LinkedHashSet<>();
        for (String id : inputFileIds) {
            if (!CommonUtils.isBlank(id)) {
                uniqueIds.add(id.trim());
            }
        }
        return uniqueIds;
    }

    private byte[] readBoundedStream(String objectKey, long maxBytes) {
        try (InputStream in = objectStorageService.getStream(objectKey)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0L;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_input_files_too_large");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
        }
    }


    private static String sanitizeFlatFilename(String raw) {
        if (CommonUtils.isBlank(raw)) {
            return "input_file";
        }
        String base = Path.of(raw.replace('\\', '/')).getFileName().toString().trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return "input_file";
        }
        return base.length() > 255 ? base.substring(0, 255) : base;
    }

    static String dedupeFilename(
            String filename, Set<String> allocatedLower, Map<String, Integer> nextSuffix) {
        String baseKey = filename.toLowerCase(Locale.ROOT);
        if (allocatedLower.add(baseKey)) {
            return filename;
        }
        int dot = filename.lastIndexOf('.');
        String stem = dot > 0 ? filename.substring(0, dot) : filename;
        String ext = dot > 0 ? filename.substring(dot) : "";
        int idx = Math.max(2, nextSuffix.getOrDefault(baseKey, 2));
        while (true) {
            String candidate = stem + "_" + idx + ext;
            idx++;
            if (allocatedLower.add(candidate.toLowerCase(Locale.ROOT))) {
                nextSuffix.put(baseKey, idx);
                return candidate;
            }
        }
    }
}
