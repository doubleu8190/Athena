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
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxToolExecutor.class);

    private static final int STREAM_BUFFER_BYTES = 8192;
    private static final String DEFAULT_RUNTIME = "python";
    private static final String EMPTY_JSON_OBJECT = "{}";
    private static final String EXECUTION_ID_PREFIX = "sbxexec";
    private static final String LOG_KEY_PREFIX = "skill-logs/";
    private static final String LOG_KEY_SUFFIX = ".log";
    private static final String LOG_CONTENT_TYPE = "text/plain; charset=utf-8";

    private static final String ARG_SCRIPT = "script";
    private static final String ARG_RUNTIME = "runtime";
    private static final String ARG_TIMEOUT_SECONDS = "timeout_seconds";
    private static final String ARG_INPUT_FILE_IDS = "input_file_ids";

    private static final String FIELD_STATUS = "status";
    private static final String FIELD_EXECUTION_ID = "execution_id";
    private static final String FIELD_RUNTIME = "runtime";
    private static final String FIELD_EXIT_CODE = "exit_code";
    private static final String FIELD_ARTIFACTS = "artifacts";
    private static final String FIELD_SUMMARY = "summary";
    private static final String FIELD_TRUNCATED = "truncated";

    private static final String ERROR_ISOLATION_REQUIRED = "sandbox_isolation_required";
    private static final String ERROR_CONTEXT_INVALID = "tool_context_invalid";
    private static final String ERROR_SCRIPT_INVALID = "sandbox_script_invalid";
    private static final String ERROR_SANDBOX_CANCELLED = "sandbox_cancelled";
    private static final String ERROR_TOOL_CANCELLED = "tool_cancelled";
    private static final String ERROR_EXECUTION_FAILED = "sandbox_execution_failed";
    private static final String ERROR_EXECUTION_TIMEOUT = "sandbox_execution_timeout";
    private static final String ERROR_FILE_NOT_FOUND = "session_file_not_found";
    private static final String ERROR_INPUT_FILES_TOO_LARGE = "sandbox_input_files_too_large";
    private static final String ERROR_FILE_STORAGE_UNAVAILABLE = "file_storage_unavailable";
    private static final String ERROR_SANDBOX_BUSY = "sandbox_busy";
    private static final String ERROR_SANDBOX_TIMEOUT = "sandbox_timeout";
    private static final String ERROR_SANDBOX_AUTH_FAILED = "sandbox_auth_failed";
    private static final String ERROR_SANDBOX_UNAVAILABLE = "sandbox_unavailable";
    private static final String ERROR_SANDBOX_REQUEST_INVALID = "sandbox_request_invalid";

    private final SandboxProperties sandboxProperties;
    private final SandboxExecutionClient sandboxExecutionClient;
    private final SessionFileMapper sessionFileMapper;
    private final SessionFileService sessionFileService;
    private final ObjectStorageService objectStorageService;

    private static final class InputFileBatchState {
        private final long maxTotalBytes;
        private final Set<String> allocatedLowerNames = new HashSet<>();
        private final Map<String, Integer> nextSuffixByBase = new LinkedHashMap<>();
        private long totalReadBytes;

        private InputFileBatchState(long maxTotalBytes) {
            this.maxTotalBytes = maxTotalBytes;
        }

        private long remainingBytes() {
            return maxTotalBytes - totalReadBytes;
        }

        private void recordRead(long byteCount) {
            totalReadBytes += byteCount;
        }

        private String allocateSafeFilename(String originalFilename) {
            return SandboxModels.dedupeFilename(
                    SandboxModels.sanitizeFlatFilename(originalFilename, true),
                    allocatedLowerNames,
                    nextSuffixByBase);
        }
    }

    private record ArtifactPersistContext(
            String sessionId,
            String ownerId,
            String toolCallRecordId,
            long maxFileBytes,
            long maxTotalBytes) {
    }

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

    public boolean isAvailable() {
        return sandboxProperties.toolEnabled()
                && sandboxExecutionClient.isIsolatedRuntimeAvailable();
    }

    public SandboxToolOutcome execute(SandboxToolInvocation invocation) {
        Optional<SandboxToolOutcome> preconditionError = checkPreconditions(invocation);
        if (preconditionError.isPresent()) {
            return preconditionError.get();
        }
        Map<String, Object> arguments = invocation.arguments() != null ? invocation.arguments() : Map.of();

        String runtime;
        try {
            runtime = resolveRuntime(arguments);
        } catch (DomainException exception) {
            return SandboxToolOutcome.error(
                    exception.getCode(), "不支持的沙盒运行环境，仅支持 python、bash、sh、node、auto。");
        }

        Optional<SandboxToolOutcome> scriptError = validateScript(arguments.get(ARG_SCRIPT));
        if (scriptError.isPresent()) {
            return scriptError.get();
        }
        String script = (String) arguments.get(ARG_SCRIPT);

        Duration timeout = Duration.ofSeconds(SandboxModels.resolveTimeoutSeconds(
                SandboxModels.extractExplicitTimeoutSeconds(arguments.get(ARG_TIMEOUT_SECONDS)),
                sandboxProperties));
        List<String> mergedInputIds = SandboxModels.mergeInputFileIds(
                invocation.runInputFileIds(), arguments.get(ARG_INPUT_FILE_IDS));

        List<SandboxInputFile> inputFiles;
        try {
            inputFiles = loadInputFiles(invocation.sessionId(), invocation.ownerId(), mergedInputIds);
        } catch (DomainException exception) {
            return SandboxToolOutcome.error(exception.getCode(), "沙盒输入文件加载失败或无权访问。");
        }

        String executionId = Ids.newId(EXECUTION_ID_PREFIX);
        SandboxExecutionRequest request = new SandboxExecutionRequest(
                executionId,
                runtime,
                null,
                null,
                script,
                EMPTY_JSON_OBJECT,
                timeout,
                inputFiles,
                invocation.idempotencyKey());
        return invokeRemoteSandbox(invocation, runtime, executionId, request);
    }

    public List<SandboxInputFile> loadInputFiles(
            String sessionId, String ownerId, List<String> inputFileIds) {
        if (CommonUtils.isBlank(sessionId) || CommonUtils.isBlank(ownerId)) {
            return List.of();
        }
        List<String> uniqueIds = SandboxModels.mergeInputFileIds(inputFileIds, null);
        if (uniqueIds.isEmpty()) {
            return List.of();
        }

        InputFileBatchState batchState = new InputFileBatchState(sandboxProperties.maxInputTotalBytes());
        List<SandboxInputFile> loadedFiles = new ArrayList<>(uniqueIds.size());
        for (String fileId : uniqueIds) {
            SandboxInputFile loadedFile = loadSingleInputFile(sessionId, ownerId, fileId, batchState);
            batchState.recordRead(loadedFile.content().length);
            loadedFiles.add(loadedFile);
        }
        return List.copyOf(loadedFiles);
    }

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

        ArtifactPersistContext context = new ArtifactPersistContext(
                sessionId,
                ownerId,
                toolCallRecordId,
                sandboxProperties.maxArtifactBytes(),
                sandboxProperties.maxArtifactsTotalBytes());
        List<SavedArtifactInfo> savedArtifacts = new ArrayList<>();
        long totalPersistedBytes = 0L;
        int artifactLimit = Math.min(artifacts.size(), sandboxProperties.maxArtifacts());

        for (int index = 0; index < artifactLimit; index++) {
            SandboxArtifactFile artifact = artifacts.get(index);
            if (!isEligibleArtifact(artifact, totalPersistedBytes, context)) {
                continue;
            }
            Optional<SavedArtifactInfo> saved = persistSingleArtifact(context, index, artifact);
            if (saved.isPresent()) {
                totalPersistedBytes += artifact.content().length;
                savedArtifacts.add(saved.get());
            }
        }
        return List.copyOf(savedArtifacts);
    }

    private SandboxToolOutcome invokeRemoteSandbox(
            SandboxToolInvocation invocation,
            String runtime,
            String executionId,
            SandboxExecutionRequest request) {
        SandboxExecutionResult executionResult;
        try {
            executionResult = sandboxExecutionClient.execute(request, invocation.control());
        } catch (DomainException exception) {
            if (ERROR_SANDBOX_CANCELLED.equals(exception.getCode())) {
                return SandboxToolOutcome.error(ERROR_TOOL_CANCELLED, "工具调用已取消。");
            }
            return SandboxToolOutcome.error(exception.getCode(), mapSandboxErrorMessage(exception.getCode()));
        } catch (Exception exception) {
            LOGGER.error("sandbox_execute_failed execution_id={}", executionId, exception);
            return SandboxToolOutcome.error(ERROR_EXECUTION_FAILED, "沙盒脚本执行失败。");
        }

        List<SavedArtifactInfo> savedArtifacts = persistArtifacts(
                invocation.sessionId(),
                invocation.ownerId(),
                invocation.toolCallRecordId(),
                executionResult.artifacts());
        uploadExecutionLogQuietly(invocation.runId(), executionId, executionResult.output());
        return buildExecutionOutcome(executionId, runtime, executionResult, savedArtifacts);
    }

    private SandboxInputFile loadSingleInputFile(
            String sessionId,
            String ownerId,
            String fileId,
            InputFileBatchState batchState) {
        SessionFileEntity entity = sessionFileMapper.getVisible(sessionId, ownerId, fileId);
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, ERROR_FILE_NOT_FOUND);
        }
        long declaredSize = entity.getSizeBytes() != null ? entity.getSizeBytes() : 0L;
        if (declaredSize < 0 || declaredSize > batchState.remainingBytes()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_INPUT_FILES_TOO_LARGE);
        }
        byte[] content = readBoundedStream(entity.getObjectKey(), batchState.remainingBytes());
        String safeName = batchState.allocateSafeFilename(entity.getFilename());
        return new SandboxInputFile(safeName, content);
    }

    private boolean isEligibleArtifact(
            SandboxArtifactFile artifact,
            long totalPersistedBytes,
            ArtifactPersistContext context) {
        if (artifact == null || artifact.content() == null || artifact.filename() == null) {
            return false;
        }
        int contentLength = artifact.content().length;
        if (contentLength > context.maxFileBytes()
                || totalPersistedBytes + contentLength > context.maxTotalBytes()) {
            LOGGER.warn(
                    "sandbox_artifact_skipped_too_large tool_call_id={} filename={} size={}",
                    context.toolCallRecordId(),
                    artifact.filename(),
                    contentLength);
            return false;
        }
        return true;
    }

    private Optional<SavedArtifactInfo> persistSingleArtifact(
            ArtifactPersistContext context,
            int index,
            SandboxArtifactFile artifact) {
        try {
            SessionFileResponse savedFile = sessionFileService.saveArtifact(
                    context.sessionId(),
                    context.ownerId(),
                    context.toolCallRecordId(),
                    index,
                    artifact.filename(),
                    artifact.content());
            return Optional.of(new SavedArtifactInfo(
                    savedFile.id(),
                    savedFile.filename(),
                    savedFile.mimeType(),
                    savedFile.sizeBytes(),
                    index));
        } catch (Exception exception) {
            // 单个产物持久化失败不阻断其余产物与主执行结果返回
            LOGGER.warn(
                    "sandbox_artifact_persist_failed tool_call_id={} index={} filename={}",
                    context.toolCallRecordId(),
                    index,
                    artifact.filename(),
                    exception);
            return Optional.empty();
        }
    }

    private byte[] readBoundedStream(String objectKey, long maxBytes) {
        try (InputStream inputStream = objectStorageService.getStream(objectKey)) {
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            byte[] buffer = new byte[STREAM_BUFFER_BYTES];
            long totalBytes = 0L;
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                totalBytes += bytesRead;
                if (totalBytes > maxBytes) {
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_INPUT_FILES_TOO_LARGE);
                }
                outputStream.write(buffer, 0, bytesRead);
            }
            return outputStream.toByteArray();
        } catch (IOException exception) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, ERROR_FILE_STORAGE_UNAVAILABLE);
        }
    }

    private Optional<SandboxToolOutcome> checkPreconditions(SandboxToolInvocation invocation) {
        if (!isAvailable()) {
            return Optional.of(SandboxToolOutcome.error(
                    ERROR_ISOLATION_REQUIRED, "即时脚本执行仅在远程隔离沙盒可用时启用。"));
        }
        if (invocation == null || CommonUtils.isBlank(invocation.ownerId())) {
            return Optional.of(SandboxToolOutcome.error(
                    ERROR_CONTEXT_INVALID, "执行上下文缺少有效用户标识。"));
        }
        return Optional.empty();
    }

    private static String resolveRuntime(Map<String, Object> arguments) {
        String rawRuntime = arguments.get(ARG_RUNTIME) instanceof String value ? value : DEFAULT_RUNTIME;
        return SandboxModels.normalizeRuntime(rawRuntime);
    }

    private static Optional<SandboxToolOutcome> validateScript(Object rawScript) {
        if (!(rawScript instanceof String script) || script.isBlank() || script.indexOf('\0') >= 0) {
            return Optional.of(SandboxToolOutcome.error(
                    ERROR_SCRIPT_INVALID, "脚本内容不能为空且不得包含空字符。"));
        }
        if (script.length() > SandboxModels.MAX_INLINE_SCRIPT_CHARS) {
            return Optional.of(SandboxToolOutcome.error(
                    ERROR_SCRIPT_INVALID,
                    "脚本长度超过上限（" + SandboxModels.MAX_INLINE_SCRIPT_CHARS + " 字符）。"));
        }
        return Optional.empty();
    }

    private static SandboxToolOutcome buildExecutionOutcome(
            String executionId,
            String runtime,
            SandboxExecutionResult executionResult,
            List<SavedArtifactInfo> savedArtifacts) {
        String outputText = buildOutputText(
                executionResult.output(), savedArtifacts, executionResult.artifactsTruncated());
        boolean truncated = executionResult.truncated()
                || (executionResult.output() != null
                        && executionResult.output().length() > SandboxModels.MAX_OUTPUT_CHARS);

        if (executionResult.timedOut()) {
            String message = outputText.isBlank() ? "沙盒脚本执行超时。" : outputText;
            return SandboxToolOutcome.error(ERROR_EXECUTION_TIMEOUT, message);
        }
        if (executionResult.exitCode() != 0) {
            String message = outputText.isBlank()
                    ? "沙盒脚本退出码非零: " + executionResult.exitCode()
                    : outputText;
            return SandboxToolOutcome.error(ERROR_EXECUTION_FAILED, message);
        }

        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put(FIELD_STATUS, "ok");
        outcome.put(FIELD_EXECUTION_ID, executionId);
        outcome.put(FIELD_RUNTIME, runtime);
        outcome.put(FIELD_EXIT_CODE, executionResult.exitCode());
        outcome.put(FIELD_ARTIFACTS, savedArtifacts.stream().map(SavedArtifactInfo::toMap).toList());
        outcome.put(
                FIELD_SUMMARY,
                savedArtifacts.isEmpty()
                        ? "沙盒脚本执行成功"
                        : "沙盒脚本执行成功，已生成 " + savedArtifacts.size() + " 个产出文件");
        outcome.put(FIELD_TRUNCATED, truncated);
        return SandboxToolOutcome.ok(outputText, outcome);
    }

    private void uploadExecutionLogQuietly(String runId, String executionId, String output) {
        if (CommonUtils.isBlank(runId) || output == null || output.isEmpty()) {
            return;
        }
        String logKey = LOG_KEY_PREFIX + runId + "/" + executionId + LOG_KEY_SUFFIX;
        try {
            byte[] logBytes = output.getBytes(StandardCharsets.UTF_8);
            if (logBytes.length > SandboxModels.MAX_LOG_BYTES) {
                logBytes = Arrays.copyOf(logBytes, SandboxModels.MAX_LOG_BYTES);
            }
            objectStorageService.putBytes(logKey, logBytes, LOG_CONTENT_TYPE);
        } catch (Exception exception) {
            LOGGER.warn("sandbox_log_upload_failed execution_id={}", executionId, exception);
        }
    }

    private static String buildOutputText(
            String rawOutput,
            List<SavedArtifactInfo> savedArtifacts,
            boolean artifactsTruncated) {
        String output = rawOutput != null ? rawOutput : "";
        if (output.length() > SandboxModels.MAX_OUTPUT_CHARS) {
            output = output.substring(0, SandboxModels.MAX_OUTPUT_CHARS);
        }
        if (savedArtifacts.isEmpty() && !artifactsTruncated) {
            return output;
        }
        StringBuilder textBuilder = new StringBuilder(output);
        if (!output.isEmpty() && !output.endsWith("\n")) {
            textBuilder.append('\n');
        }
        if (!savedArtifacts.isEmpty()) {
            textBuilder.append("[沙盒产出文件已保存至会话文件]\n");
            for (SavedArtifactInfo artifactInfo : savedArtifacts) {
                textBuilder.append("- ")
                        .append(artifactInfo.filename())
                        .append(" (file_id=")
                        .append(artifactInfo.fileId())
                        .append(", mime_type=")
                        .append(artifactInfo.mimeType())
                        .append(", size_bytes=")
                        .append(artifactInfo.sizeBytes())
                        .append(")\n");
            }
        }
        if (artifactsTruncated) {
            textBuilder.append("[提示] 部分超出数量或体积限制的产出文件已被跳过。\n");
        }
        return textBuilder.toString();
    }

    private static String mapSandboxErrorMessage(String code) {
        return switch (code) {
            case ERROR_SANDBOX_BUSY -> "沙盒执行并发已满，请稍后重试。";
            case ERROR_SANDBOX_TIMEOUT -> "沙盒服务响应超时。";
            case ERROR_SANDBOX_AUTH_FAILED, ERROR_SANDBOX_UNAVAILABLE -> "沙盒执行服务当前不可用。";
            case ERROR_SANDBOX_REQUEST_INVALID -> "沙盒执行请求参数不合法。";
            default -> "沙盒脚本执行失败。";
        };
    }
}
