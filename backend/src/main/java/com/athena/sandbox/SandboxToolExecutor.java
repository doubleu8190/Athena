package com.athena.sandbox;

import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.config.properties.SandboxProperties;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SandboxToolInvocation;
import com.athena.sandbox.SandboxModels.SandboxToolOutcome;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 通用沙盒脚本工具执行器与工作区文件服务（供内置 sandbox_execute 工具与技能脚本执行器调用）。
 */
@Service
public class SandboxToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(SandboxToolExecutor.class);

    private final SandboxProperties sandboxProperties;
    private final SandboxExecutionClient sandboxExecutionClient;
    private final SessionFileMapper sessionFileMapper;
    private final SessionFileService sessionFileService;
    private final ObjectStorageService objectStorageService;

    @Autowired
    public SandboxToolExecutor(
            SandboxProperties sandboxProperties,
            SandboxExecutionClient sandboxExecutionClient,
            SessionFileMapper sessionFileMapper,
            SessionFileService sessionFileService,
            ObjectStorageService objectStorageService) {
        this.sandboxProperties = sandboxProperties;
        this.sandboxExecutionClient = sandboxExecutionClient;
        this.sessionFileMapper = sessionFileMapper;
        this.sessionFileService = sessionFileService;
        this.objectStorageService = objectStorageService;
    }

    /**
     * 判断当前是否允许对外开放即时沙盒脚本执行（仅在开启工具开关且具备强隔离远程运行时可用）。
     */
    public boolean isAvailable() {
        return sandboxProperties.toolEnabled()
                && sandboxExecutionClient.isIsolatedRuntimeAvailable();
    }

    /**
     * 在隔离沙盒中执行模型编写的任意受控脚本，挂载会话输入文件并回收产出文件。
     */
    public SandboxToolOutcome execute(SandboxToolInvocation invocation) {
        SandboxToolOutcome guardError = checkPreconditions(invocation);
        if (guardError != null) {
            return guardError;
        }
        Map<String, Object> safeArgs = invocation.arguments() != null ? invocation.arguments() : Map.of();

        String runtime;
        try {
            runtime = resolveRuntime(safeArgs);
        } catch (DomainException e) {
            return SandboxToolOutcome.error(
                    e.getCode(), "不支持的沙盒运行环境，仅支持 python、bash、sh、node、auto。");
        }

        SandboxToolOutcome scriptError = validateScript(safeArgs.get("script"));
        if (scriptError != null) {
            return scriptError;
        }
        String script = (String) safeArgs.get("script");

        Duration timeout = Duration.ofSeconds(SandboxModels.resolveTimeoutSeconds(
                SandboxModels.extractExplicitTimeoutSeconds(safeArgs.get("timeout_seconds")),
                sandboxProperties));
        List<String> mergedInputIds = SandboxModels.mergeInputFileIds(
                invocation.runInputFileIds(), safeArgs.get("input_file_ids"));

        List<SandboxInputFile> inputFiles;
        try {
            inputFiles = loadInputFiles(
                    invocation.sessionId(), invocation.ownerId(), mergedInputIds);
        } catch (DomainException e) {
            return SandboxToolOutcome.error(e.getCode(), "沙盒输入文件加载失败或无权访问。");
        }

        String executionId = Ids.newId("sbxexec");
        SandboxExecutionResult execResult;
        try {
            execResult = sandboxExecutionClient.execute(
                    new SandboxExecutionRequest(
                            executionId,
                            runtime,
                            null,
                            null,
                            script,
                            "{}",
                            timeout,
                            inputFiles,
                            invocation.idempotencyKey()),
                    invocation.control());
        } catch (DomainException e) {
            if ("sandbox_cancelled".equals(e.getCode())) {
                return SandboxToolOutcome.error("tool_cancelled", "工具调用已取消。");
            }
            return SandboxToolOutcome.error(e.getCode(), mapSandboxErrorMessage(e.getCode()));
        } catch (Exception e) {
            log.error("sandbox_execute_failed execution_id={}", executionId, e);
            return SandboxToolOutcome.error("sandbox_execution_failed", "沙盒脚本执行失败。");
        }

        List<SavedArtifactInfo> savedArtifacts = persistArtifacts(
                invocation.sessionId(),
                invocation.ownerId(),
                invocation.toolCallRecordId(),
                execResult.artifacts());
        uploadExecutionLogQuietly(invocation.runId(), executionId, execResult.output());
        return buildExecutionOutcome(executionId, runtime, execResult, savedArtifacts);
    }

    /**
     * 按实时会话归属权加载并校验待挂载到沙盒 /workspace/inputs 的输入文件集合。
     */
    public List<SandboxInputFile> loadInputFiles(
            String sessionId, String ownerId, List<String> inputFileIds) {
        if (CommonUtils.isBlank(sessionId) || CommonUtils.isBlank(ownerId)) {
            return List.of();
        }
        List<String> uniqueIds = SandboxModels.mergeInputFileIds(inputFileIds, null);
        if (uniqueIds.isEmpty()) {
            return List.of();
        }

        long maxTotalBytes = sandboxProperties.maxInputTotalBytes();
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
        int maxFiles = sandboxProperties.maxArtifacts();
        long maxFileBytes = sandboxProperties.maxArtifactBytes();
        long maxTotalBytes = sandboxProperties.maxArtifactsTotalBytes();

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
        String safeName = SandboxModels.dedupeFilename(
                SandboxModels.sanitizeFlatFilename(entity.getFilename(), true),
                allocatedLower,
                nextSuffix);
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

    private SandboxToolOutcome checkPreconditions(SandboxToolInvocation invocation) {
        if (!isAvailable()) {
            return SandboxToolOutcome.error(
                    "sandbox_isolation_required", "即时脚本执行仅在远程隔离沙盒可用时启用。");
        }
        if (invocation == null || CommonUtils.isBlank(invocation.ownerId())) {
            return SandboxToolOutcome.error("tool_context_invalid", "执行上下文缺少有效用户标识。");
        }
        return null;
    }

    private static String resolveRuntime(Map<String, Object> safeArgs) {
        String rawRuntime = safeArgs.get("runtime") instanceof String s ? s : "python";
        return SandboxModels.normalizeRuntime(rawRuntime);
    }

    private static SandboxToolOutcome validateScript(Object rawScript) {
        if (!(rawScript instanceof String script) || script.isBlank() || script.indexOf('\0') >= 0) {
            return SandboxToolOutcome.error("sandbox_script_invalid", "脚本内容不能为空且不得包含空字符。");
        }
        if (script.length() > SandboxModels.MAX_INLINE_SCRIPT_CHARS) {
            return SandboxToolOutcome.error(
                    "sandbox_script_invalid",
                    "脚本长度超过上限（" + SandboxModels.MAX_INLINE_SCRIPT_CHARS + " 字符）。");
        }
        return null;
    }

    @SuppressWarnings("null")
    private static SandboxToolOutcome buildExecutionOutcome(
            String executionId,
            String runtime,
            SandboxExecutionResult execResult,
            List<SavedArtifactInfo> savedArtifacts) {
        String outputText = buildOutputText(
                execResult.output(), savedArtifacts, execResult.artifactsTruncated());
        boolean truncated = execResult.truncated()
                || (execResult.output() != null
                        && execResult.output().length() > SandboxModels.MAX_OUTPUT_CHARS);

        if (execResult.timedOut()) {
            String msg = outputText.isBlank() ? "沙盒脚本执行超时。" : outputText;
            return SandboxToolOutcome.error("sandbox_execution_timeout", msg);
        }
        if (execResult.exitCode() != 0) {
            String msg = outputText.isBlank()
                    ? "沙盒脚本退出码非零: " + execResult.exitCode()
                    : outputText;
            return SandboxToolOutcome.error("sandbox_execution_failed", msg);
        }

        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("execution_id", executionId);
        outcome.put("runtime", runtime);
        outcome.put("exit_code", execResult.exitCode());
        outcome.put("artifacts", savedArtifacts.stream().map(SavedArtifactInfo::toMap).toList());
        outcome.put(
                "summary",
                savedArtifacts.isEmpty()
                        ? "沙盒脚本执行成功"
                        : "沙盒脚本执行成功，已生成 " + savedArtifacts.size() + " 个产出文件");
        outcome.put("truncated", truncated);
        return SandboxToolOutcome.ok(outputText, outcome);
    }

    private void uploadExecutionLogQuietly(String runId, String executionId, String output) {
        if (CommonUtils.isBlank(runId) || output == null || output.isEmpty()) {
            return;
        }
        String logKey = "skill-logs/" + runId + "/" + executionId + ".log";
        try {
            byte[] logBytes = output.getBytes(StandardCharsets.UTF_8);
            if (logBytes.length > SandboxModels.MAX_LOG_BYTES) {
                byte[] sliced = new byte[SandboxModels.MAX_LOG_BYTES];
                System.arraycopy(logBytes, 0, sliced, 0, SandboxModels.MAX_LOG_BYTES);
                logBytes = sliced;
            }
            objectStorageService.putBytes(logKey, logBytes, "text/plain; charset=utf-8");
        } catch (Exception e) {
            log.warn("sandbox_log_upload_failed execution_id={}", executionId, e);
        }
    }

    private static String buildOutputText(
            String rawOutput,
            List<SavedArtifactInfo> savedArtifacts,
            boolean artifactsTruncated) {
        String safe = rawOutput != null ? rawOutput : "";
        if (safe.length() > SandboxModels.MAX_OUTPUT_CHARS) {
            safe = safe.substring(0, SandboxModels.MAX_OUTPUT_CHARS);
        }
        if (savedArtifacts.isEmpty() && !artifactsTruncated) {
            return safe;
        }
        StringBuilder sb = new StringBuilder(safe);
        if (!safe.isEmpty() && !safe.endsWith("\n")) {
            sb.append('\n');
        }
        if (!savedArtifacts.isEmpty()) {
            sb.append("[沙盒产出文件已保存至会话文件]\n");
            for (SavedArtifactInfo info : savedArtifacts) {
                sb.append("- ")
                        .append(info.filename())
                        .append(" (file_id=")
                        .append(info.fileId())
                        .append(", mime_type=")
                        .append(info.mimeType())
                        .append(", size_bytes=")
                        .append(info.sizeBytes())
                        .append(")\n");
            }
        }
        if (artifactsTruncated) {
            sb.append("[提示] 部分超出数量或体积限制的产出文件已被跳过。\n");
        }
        return sb.toString();
    }

    private static String mapSandboxErrorMessage(String code) {
        return switch (code) {
            case "sandbox_busy" -> "沙盒执行并发已满，请稍后重试。";
            case "sandbox_timeout" -> "沙盒服务响应超时。";
            case "sandbox_auth_failed", "sandbox_unavailable" -> "沙盒执行服务当前不可用。";
            case "sandbox_request_invalid" -> "沙盒执行请求参数不合法。";
            default -> "沙盒脚本执行失败。";
        };
    }
}
