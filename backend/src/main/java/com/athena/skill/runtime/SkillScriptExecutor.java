package com.athena.skill.runtime;

import com.athena.common.Ids;
import com.athena.common.JsonSchemaArgumentsValidator;
import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.SkillProperties;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.sandbox.SandboxWorkspaceService;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 技能脚本受控沙箱执行器与技能包文本资源读取器。
 */
@Service
public class SkillScriptExecutor {

    private static final Logger log = LoggerFactory.getLogger(SkillScriptExecutor.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final int MAX_LOG_BYTES = SandboxModels.MAX_LOG_BYTES;
    private static final int MAX_OUTPUT_CHARS = SandboxModels.MAX_OUTPUT_CHARS;
    private static final int MAX_RESOURCE_TEXT_BYTES = 512 * 1024;

    private final SkillPackageService packageService;
    private final ObjectStorageService objectStorageService;
    private final SkillExecutionMapper executionMapper;
    private final Duration executionTimeout;
    private final JsonSchemaArgumentsValidator argumentsValidator;
    private final SandboxExecutionClient sandboxExecutionClient;
    private final SandboxWorkspaceService workspaceService;

    @Autowired
    public SkillScriptExecutor(
            SkillProperties skillProperties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            JsonSchemaArgumentsValidator argumentsValidator,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxWorkspaceService workspaceService) {
        this(
                packageService,
                objectStorageService,
                executionMapper,
                resolveTimeout(skillProperties),
                argumentsValidator,
                sandboxExecutionClient,
                workspaceService);
    }

    public SkillScriptExecutor(
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            Duration executionTimeout,
            JsonSchemaArgumentsValidator argumentsValidator,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxWorkspaceService workspaceService) {
        this.packageService = Objects.requireNonNull(packageService, "packageService");
        this.objectStorageService = Objects.requireNonNull(objectStorageService, "objectStorageService");
        this.executionMapper = Objects.requireNonNull(executionMapper, "executionMapper");
        this.executionTimeout = Objects.requireNonNull(executionTimeout, "executionTimeout");
        this.argumentsValidator = Objects.requireNonNull(argumentsValidator, "argumentsValidator");
        this.sandboxExecutionClient = Objects.requireNonNull(sandboxExecutionClient, "sandboxExecutionClient");
        this.workspaceService = workspaceService;
    }

    public Duration getExecutionTimeout() {
        return executionTimeout;
    }

    private static Duration resolveTimeout(SkillProperties properties) {
        int seconds = properties != null && properties.getExecutionTimeoutSeconds() > 0
                ? properties.getExecutionTimeoutSeconds()
                : new SkillProperties().getExecutionTimeoutSeconds();
        return Duration.ofSeconds(seconds);
    }

    /**
     * 读取技能指南正文（供 builtin_skill_load 调用）。
     */
    public String loadSkillGuide(SkillEntity skill, SkillVersionEntity version) {
        if (skill == null || version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        return version.getGuide() != null ? version.getGuide() : "";
    }

    /**
     * 从技能包读取受控文本资源文件内容（供 builtin_skill_read_resource 调用）。
     */
    public String readSkillResource(
            SkillEntity skill, SkillVersionEntity version, String resourcePath) {
        if (skill == null || version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        String normalizedPath = SkillPackageService.validateMemberPath(resourcePath, false);
        if ("SKILL.md".equals(normalizedPath)) {
            return loadSkillGuide(skill, version);
        }
        validateTextResourceMetadata(version, normalizedPath);
        return extractZipTextEntry(version.getObjectKey(), normalizedPath);
    }

    private static void validateTextResourceMetadata(
            SkillVersionEntity version, String normalizedPath) {
        List<SkillModels.SkillPackageResourceResponse> files = version.getManifest() != null
                ? version.getManifest().files()
                : List.of();
        SkillModels.SkillPackageResourceResponse target = files.stream()
                .filter(f -> normalizedPath.equals(f.path()))
                .findFirst()
                .orElseThrow(
                        () -> new DomainException(
                                HttpStatus.NOT_FOUND, "skill_resource_not_found"));
        if (!target.text()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_resource_not_text");
        }
        if (version.getObjectKey() == null || version.getObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_resource_not_found");
        }
    }

    private String extractZipTextEntry(String objectKey, String normalizedPath) {
        try (InputStream pkgStream = packageService.openPackageStream(objectKey);
                ZipInputStream zis = new ZipInputStream(pkgStream, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory() && normalizedPath.equals(entry.getName())) {
                    return readBoundedUtf8(zis);
                }
                zis.closeEntry();
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable");
        }
        throw new DomainException(HttpStatus.NOT_FOUND, "skill_resource_not_found");
    }

    private static String readBoundedUtf8(ZipInputStream zis) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        int total = 0;
        while ((read = zis.read(buf)) != -1) {
            total += read;
            if (total > MAX_RESOURCE_TEXT_BYTES) {
                break;
            }
            out.write(buf, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /**
     * 脚本执行结果模型。
     */
    public record ScriptExecutionOutcome(
            boolean success,
            String executionId,
            String outputText,
            String errorCode,
            List<SavedArtifactInfo> artifacts) {

        public ScriptExecutionOutcome(
                boolean success, String executionId, String outputText, String errorCode) {
            this(success, executionId, outputText, errorCode, List.of());
        }
    }

    /**
     * 执行技能包内声明的受控脚本（向后兼容 8 参数签名）。
     */
    public ScriptExecutionOutcome executeScript(
            String runId,
            String sessionId,
            String toolCallRecordId,
            SkillEntity skill,
            SkillVersionEntity version,
            String scriptPath,
            Map<String, Object> parameters,
            List<String> inputFileIds) {
        return executeScript(
                runId,
                sessionId,
                toolCallRecordId,
                skill,
                version,
                scriptPath,
                parameters,
                inputFileIds,
                null);
    }

    /**
     * 通过隔离沙盒客户端执行技能包内指定脚本（支持 Python / Bash / Node.js），挂载输入文件并落库产物与执行记录。
     */
    public ScriptExecutionOutcome executeScript(
            String runId,
            String sessionId,
            String toolCallRecordId,
            SkillEntity skill,
            SkillVersionEntity version,
            String scriptPath,
            Map<String, Object> parameters,
            List<String> inputFileIds,
            String ownerId) {
        String normalizedScript = validateScriptExecutionRequest(toolCallRecordId, version, scriptPath, parameters);
        String paramsJson = serializeParameters(parameters);
        SkillExecutionEntity record = insertRunningExecution(
                runId,
                sessionId,
                toolCallRecordId,
                skill,
                version,
                normalizedScript,
                paramsJson,
                inputFileIds);

        SandboxRunOutcome runOutcome = runInSandbox(
                record.getId(),
                sessionId,
                toolCallRecordId,
                version,
                normalizedScript,
                paramsJson,
                inputFileIds,
                ownerId);

        LogUploadOutcome logOutcome = uploadExecutionLog(runId, record.getId(), runOutcome.capturedOutput(),
                runOutcome.truncated());

        finalizeExecution(record, runOutcome, logOutcome);

        String safeText = truncateOutput(runOutcome.capturedOutput());
        return new ScriptExecutionOutcome(
                runOutcome.status() == SkillExecutionStatus.SUCCEEDED,
                record.getId(),
                safeText,
                runOutcome.errorCode(),
                runOutcome.savedArtifacts());
    }

    private String validateScriptExecutionRequest(
            String toolCallRecordId,
            SkillVersionEntity version,
            String scriptPath,
            Map<String, Object> parameters) {
        if (toolCallRecordId == null || toolCallRecordId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "tool_context_invalid");
        }
        String normalizedScript = SkillPackageService.validateMemberPath(scriptPath, false);
        if (!SandboxModels.isSupportedScriptPath(normalizedScript)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_script_path_invalid");
        }
        List<SkillModels.SkillScriptResponse> scripts = version.getManifest() != null ? version.getManifest().scripts()
                : List.of();
        SkillModels.SkillScriptResponse scriptDef = scripts.stream()
                .filter(s -> normalizedScript.equals(s.path()))
                .findFirst()
                .orElseThrow(
                        () -> new DomainException(
                                HttpStatus.NOT_FOUND, "skill_script_not_found"));
        if (scriptDef.parameters() != null && !scriptDef.parameters().isEmpty()) {
            ValidationOutcome validation = argumentsValidator.validateMapArguments(
                    parameters, scriptDef.parameters(), "parameters");
            if (!validation.valid()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "tool_arguments_invalid");
            }
        }
        if (version.getObjectKey() == null || version.getObjectKey().isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_package_missing");
        }
        return normalizedScript;
    }

    private SkillExecutionEntity insertRunningExecution(
            String runId,
            String sessionId,
            String toolCallRecordId,
            SkillEntity skill,
            SkillVersionEntity version,
            String normalizedScript,
            String paramsJson,
            List<String> inputFileIds) {
        String executionId = Ids.newId("skillexec");
        Instant now = Instant.now();
        SkillExecutionEntity record = new SkillExecutionEntity();
        record.setId(executionId);
        record.setRunId(runId);
        record.setSessionId(sessionId);
        record.setToolCallId(toolCallRecordId);
        record.setSkillId(skill.getId());
        record.setSkillVersionId(version.getId());
        record.setScriptPath(normalizedScript);
        record.setInputFileIds(inputFileIds != null ? inputFileIds : List.of());
        record.setParametersSha256(
                MarkdownSkillParser.sha256Hex(paramsJson.getBytes(StandardCharsets.UTF_8)));
        record.setPythonVersion(resolvePythonVersion(version));
        record.setDependencyCheck(
                version.getDependencyCheck() != null
                        ? version.getDependencyCheck()
                        : SkillDependencyCheckResponse.defaultSatisfied(now));
        record.setStatus(SkillExecutionStatus.RUNNING);
        record.setLogTruncated(false);
        record.setResultArtifacts(List.of());
        record.setCreatedAt(now);
        executionMapper.insert(record);
        return record;
    }

    private SandboxRunOutcome runInSandbox(
            String executionId,
            String sessionId,
            String toolCallRecordId,
            SkillVersionEntity version,
            String normalizedScript,
            String paramsJson,
            List<String> inputFileIds,
            String ownerId) {
        SkillExecutionStatus finalStatus = SkillExecutionStatus.FAILED;
        String errorCode = null;
        String capturedOutput = "";
        boolean truncated = false;
        List<SavedArtifactInfo> savedArtifacts = List.of();
        boolean hasWorkspace = workspaceService != null && ownerId != null && !ownerId.isBlank();

        try {
            byte[] packageZipBytes = readPackageBytes(version.getObjectKey());
            List<SandboxInputFile> mountedInputs = hasWorkspace
                    ? workspaceService.loadInputFiles(sessionId, ownerId, inputFileIds)
                    : List.of();

            SandboxExecutionRequest request = new SandboxExecutionRequest(
                    executionId,
                    SandboxModels.inferRuntimeFromPath(normalizedScript),
                    normalizedScript,
                    packageZipBytes,
                    null,
                    paramsJson,
                    executionTimeout,
                    mountedInputs);

            SandboxExecutionResult result = sandboxExecutionClient.execute(request);
            capturedOutput = result.output() != null ? result.output() : "";
            truncated = result.truncated();

            if (result.timedOut()) {
                errorCode = "skill_execution_timeout";
            } else if (result.exitCode() != 0) {
                errorCode = "skill_execution_failed";
            } else {
                finalStatus = SkillExecutionStatus.SUCCEEDED;
            }

            if (hasWorkspace && result.artifacts() != null && !result.artifacts().isEmpty()) {
                savedArtifacts = workspaceService.persistArtifacts(
                        sessionId, ownerId, toolCallRecordId, result.artifacts());
            }
        } catch (DomainException e) {
            errorCode = "sandbox_timeout".equals(e.getCode())
                    ? "skill_execution_timeout"
                    : e.getCode();
        } catch (Exception e) {
            log.error("skill_script_execution_error execution_id={}", executionId, e);
            errorCode = "skill_execution_failed";
        }
        return new SandboxRunOutcome(finalStatus, errorCode, capturedOutput, truncated, savedArtifacts);
    }

    private LogUploadOutcome uploadExecutionLog(
            String runId, String executionId, String capturedOutput, boolean initialTruncated) {
        if (capturedOutput.isEmpty()) {
            return new LogUploadOutcome(null, null, initialTruncated);
        }
        String candidateKey = "skill-logs/" + runId + "/" + executionId + ".log";
        boolean truncated = initialTruncated;
        try {
            byte[] logBytes = capturedOutput.getBytes(StandardCharsets.UTF_8);
            if (logBytes.length > MAX_LOG_BYTES) {
                byte[] sliced = new byte[MAX_LOG_BYTES];
                System.arraycopy(logBytes, 0, sliced, 0, MAX_LOG_BYTES);
                logBytes = sliced;
                truncated = true;
            }
            objectStorageService.putBytes(candidateKey, logBytes, "text/plain; charset=utf-8");
            return new LogUploadOutcome(candidateKey, null, truncated);
        } catch (Exception e) {
            log.warn("skill_log_upload_failed execution_id={}", executionId, e);
            return new LogUploadOutcome(null, "skill_log_upload_failed", truncated);
        }
    }

    private void finalizeExecution(
            SkillExecutionEntity record,
            SandboxRunOutcome runOutcome,
            LogUploadOutcome logOutcome) {
        record.setStatus(runOutcome.status());
        record.setErrorCode(runOutcome.errorCode());
        record.setCleanupErrorCode(null);
        record.setLogObjectKey(logOutcome.logObjectKey());
        record.setLogTruncated(logOutcome.truncated());
        record.setLogErrorCode(logOutcome.logErrorCode());
        record.setResultArtifacts(runOutcome.savedArtifacts());
        record.setFinishedAt(Instant.now());
        executionMapper.updateById(record);
    }

    private static String serializeParameters(Map<String, Object> parameters) {
        try {
            return JSON_MAPPER.writeValueAsString(parameters != null ? parameters : Map.of());
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String resolvePythonVersion(SkillVersionEntity version) {
        if (version.getDependencyCheck() != null
                && version.getDependencyCheck().pythonVersion() != null
                && !version.getDependencyCheck().pythonVersion().isBlank()) {
            return version.getDependencyCheck().pythonVersion();
        }
        return "3.12";
    }

    private static String truncateOutput(String capturedOutput) {
        return capturedOutput.length() > MAX_OUTPUT_CHARS
                ? capturedOutput.substring(0, MAX_OUTPUT_CHARS)
                : capturedOutput;
    }

    private byte[] readPackageBytes(String objectKey) throws IOException {
        try (InputStream pkgStream = packageService.openPackageStream(objectKey);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            long total = 0L;
            int read;
            while ((read = pkgStream.read(buf)) != -1) {
                total += read;
                if (total > SkillModels.MAX_PACKAGE_ZIP_BYTES) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_too_large");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private record SandboxRunOutcome(
            SkillExecutionStatus status,
            String errorCode,
            String capturedOutput,
            boolean truncated,
            List<SavedArtifactInfo> savedArtifacts) {
    }

    private record LogUploadOutcome(
            String logObjectKey, String logErrorCode, boolean truncated) {
    }
}
