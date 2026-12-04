package com.athena.sandbox;

import com.athena.config.AthenaProperties;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    private final AthenaProperties properties;

    @Autowired
    public SandboxWorkspaceService(
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            SessionFileService sessionFileService,
            AthenaProperties properties) {
        this.sessionFileMapper = sessionFileMapper;
        this.objectStorageService = objectStorageService;
        this.sessionFileService = sessionFileService;
        this.properties = properties;
    }

    /**
     * 按实时会话归属权加载并校验待挂载到沙盒 /workspace/inputs 的输入文件集合。
     */
    public List<SandboxInputFile> loadInputFiles(
            String sessionId, String ownerId, List<String> inputFileIds) {
        if (inputFileIds == null
                || inputFileIds.isEmpty()
                || sessionId == null
                || sessionId.isBlank()
                || ownerId == null
                || ownerId.isBlank()) {
            return List.of();
        }
        Set<String> uniqueIds = new LinkedHashSet<>();
        for (String id : inputFileIds) {
            if (id != null && !id.isBlank()) {
                uniqueIds.add(id.trim());
            }
        }
        if (uniqueIds.isEmpty()) {
            return List.of();
        }

        long maxTotalBytes =
                properties.getSandbox() != null
                        ? properties.getSandbox().getMaxInputTotalBytes()
                        : 30L * 1024 * 1024;
        long totalRead = 0L;
        List<SandboxInputFile> loaded = new ArrayList<>(uniqueIds.size());
        Set<String> allocatedLower = new java.util.HashSet<>();
        Map<String, Integer> nextSuffix = new LinkedHashMap<>();

        for (String fileId : uniqueIds) {
            SessionFileEntity entity = sessionFileMapper.getVisible(sessionId, ownerId, fileId);
            if (entity == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "session_file_not_found");
            }
            long declaredSize = entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L;
            if (declaredSize < 0 || totalRead + declaredSize > maxTotalBytes) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_input_files_too_large");
            }
            long remaining = maxTotalBytes - totalRead;
            byte[] content = readBoundedStream(entity.getObjectKey(), remaining);
            totalRead += content.length;

            String safeName =
                    dedupeFilename(
                            sanitizeFlatFilename(entity.getFilename()),
                            allocatedLower,
                            nextSuffix);
            loaded.add(new SandboxInputFile(safeName, content));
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
                || sessionId == null
                || sessionId.isBlank()
                || ownerId == null
                || ownerId.isBlank()
                || toolCallRecordId == null
                || toolCallRecordId.isBlank()) {
            return List.of();
        }
        int maxFiles =
                properties.getSandbox() != null ? properties.getSandbox().getMaxArtifacts() : 10;
        long maxFileBytes =
                properties.getSandbox() != null
                        ? properties.getSandbox().getMaxArtifactBytes()
                        : 20L * 1024 * 1024;
        long maxTotalBytes =
                properties.getSandbox() != null
                        ? properties.getSandbox().getMaxArtifactsTotalBytes()
                        : 50L * 1024 * 1024;

        List<SavedArtifactInfo> saved = new ArrayList<>();
        long totalPersistedBytes = 0L;
        int count = Math.min(artifacts.size(), maxFiles);
        for (int i = 0; i < count; i++) {
            SandboxArtifactFile artifact = artifacts.get(i);
            if (artifact == null || artifact.content() == null || artifact.filename() == null) {
                continue;
            }
            if (artifact.content().length > maxFileBytes
                    || totalPersistedBytes + artifact.content().length > maxTotalBytes) {
                log.warn(
                        "sandbox_artifact_skipped_too_large tool_call_id={} filename={} size={}",
                        toolCallRecordId,
                        artifact.filename(),
                        artifact.content().length);
                continue;
            }
            try {
                SessionFileResponse res =
                        sessionFileService.saveArtifact(
                                sessionId,
                                ownerId,
                                toolCallRecordId,
                                i,
                                artifact.filename(),
                                artifact.content());
                totalPersistedBytes += artifact.content().length;
                saved.add(
                        new SavedArtifactInfo(
                                res.id(),
                                res.filename(),
                                res.mimeType(),
                                res.sizeBytes(),
                                i));
            } catch (Exception e) {
                log.warn(
                        "sandbox_artifact_persist_failed tool_call_id={} index={} filename={}",
                        toolCallRecordId,
                        i,
                        artifact.filename(),
                        e);
            }
        }
        return List.copyOf(saved);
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
        if (raw == null || raw.isBlank()) {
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
