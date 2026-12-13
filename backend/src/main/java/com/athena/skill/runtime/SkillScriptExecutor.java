package com.athena.skill.runtime;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.sandbox.LocalProcessSandboxClient;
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
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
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
import java.util.Optional;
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
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    private static final int MAX_LOG_BYTES = SandboxModels.MAX_LOG_BYTES;
    private static final int MAX_OUTPUT_CHARS = SandboxModels.MAX_OUTPUT_CHARS;
    private static final int MAX_RESOURCE_TEXT_BYTES = 512 * 1024;

    private final AthenaProperties properties;
    private final SkillPackageService packageService;
    private final ObjectStorageService objectStorageService;
    private final SkillExecutionMapper executionMapper;
    private final Duration executionTimeout;
    private final ToolArgumentsValidator argumentsValidator;
    private final SandboxExecutionClient sandboxExecutionClient;
    private final SandboxWorkspaceService workspaceService;

    @Autowired
    public SkillScriptExecutor(
            AthenaProperties properties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            ToolArgumentsValidator argumentsValidator,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxWorkspaceService workspaceService) {
        this(
                properties,
                packageService,
                objectStorageService,
                executionMapper,
                DEFAULT_TIMEOUT,
                argumentsValidator,
                sandboxExecutionClient,
                workspaceService);
    }

    SkillScriptExecutor(
            AthenaProperties properties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            Duration executionTimeout) {
        this(
                properties,
                packageService,
                objectStorageService,
                executionMapper,
                executionTimeout,
                new ToolArgumentsValidator());
    }

    SkillScriptExecutor(
            AthenaProperties properties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            Duration executionTimeout,
            ToolArgumentsValidator argumentsValidator) {
        this(
                properties,
                packageService,
                objectStorageService,
                executionMapper,
                executionTimeout,
                argumentsValidator,
                new LocalProcessSandboxClient(
                        properties != null ? properties.getSandbox() : null,
                        properties != null ? properties.getSkill() : null,
                        executionTimeout),
                null);
    }

    SkillScriptExecutor(
            AthenaProperties properties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            Duration executionTimeout,
            ToolArgumentsValidator argumentsValidator,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxWorkspaceService workspaceService) {
        this.properties = properties;
        this.packageService = packageService;
        this.objectStorageService = objectStorageService;
        this.executionMapper = executionMapper;
        this.executionTimeout = executionTimeout != null ? executionTimeout : DEFAULT_TIMEOUT;
        this.argumentsValidator =
                Objects.requireNonNullElseGet(argumentsValidator, ToolArgumentsValidator::new);
        this.sandboxExecutionClient = sandboxExecutionClient;
        this.workspaceService = workspaceService;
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
        List<SkillModels.SkillPackageResourceResponse> files =
                version.getManifest() != null ? version.getManifest().files() : List.of();
        SkillModels.SkillPackageResourceResponse target =
                files.stream()
                        .filter(f -> normalizedPath.equals(f.path()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new DomainException(
                                                HttpStatus.NOT_FOUND, "skill_resource_not_found"));
        if (!target.text()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_resource_not_text");
        }
        if (version.getObjectKey() == null || version.getObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_resource_not_found");
        }

        try (InputStream pkgStream = packageService.openPackageStream(version.getObjectKey());
                ZipInputStream zis = new ZipInputStream(pkgStream, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory() && normalizedPath.equals(entry.getName())) {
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
        if (toolCallRecordId == null || toolCallRecordId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "tool_context_invalid");
        }
        String normalizedScript = SkillPackageService.validateMemberPath(scriptPath, false);
        if (!SandboxModels.isSupportedScriptPath(normalizedScript)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_script_path_invalid");
        }
        List<SkillModels.SkillScriptResponse> scripts =
                version.getManifest() != null ? version.getManifest().scripts() : List.of();
        SkillModels.SkillScriptResponse scriptDef =
                scripts.stream()
                        .filter(s -> normalizedScript.equals(s.path()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new DomainException(
                                                HttpStatus.NOT_FOUND, "skill_script_not_found"));
        if (scriptDef.parameters() != null && !scriptDef.parameters().isEmpty()) {
            ValidationResult validation =
                    argumentsValidator.validateMap(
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

        String paramsJson;
        try {
            paramsJson =
                    JSON_MAPPER.writeValueAsString(
                            parameters != null ? parameters : Map.of());
        } catch (Exception e) {
            paramsJson = "{}";
        }
        String paramsSha256 =
                MarkdownSkillParser.sha256Hex(paramsJson.getBytes(StandardCharsets.UTF_8));
        String pythonVersion =
                version.getDependencyCheck() != null
                                && version.getDependencyCheck().pythonVersion() != null
                                && !version.getDependencyCheck().pythonVersion().isBlank()
                        ? version.getDependencyCheck().pythonVersion()
                        : "3.12";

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
        record.setParametersSha256(paramsSha256);
        record.setPythonVersion(pythonVersion);
        record.setDependencyCheck(
                version.getDependencyCheck() != null
                        ? version.getDependencyCheck()
                        : SkillDependencyCheckResponse.defaultSatisfied(now));
        record.setStatus(SkillExecutionStatus.RUNNING);
        record.setLogTruncated(false);
        record.setResultArtifacts(List.of());
        record.setCreatedAt(now);
        executionMapper.insert(record);

        SkillExecutionStatus finalStatus = SkillExecutionStatus.FAILED;
        String errorCode = null;
        String capturedOutput = "";
        boolean truncated = false;
        List<SavedArtifactInfo> savedArtifacts = List.of();

        try {
            byte[] packageZipBytes = readPackageBytes(version.getObjectKey());
            List<SandboxInputFile> mountedInputs =
                    (workspaceService != null && ownerId != null && !ownerId.isBlank())
                            ? workspaceService.loadInputFiles(sessionId, ownerId, inputFileIds)
                            : List.of();

            String runtime = SandboxModels.inferRuntimeFromPath(normalizedScript);
            SandboxExecutionRequest request =
                    new SandboxExecutionRequest(
                            executionId,
                            runtime,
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

            if (workspaceService != null
                    && ownerId != null
                    && !ownerId.isBlank()
                    && result.artifacts() != null
                    && !result.artifacts().isEmpty()) {
                savedArtifacts =
                        workspaceService.persistArtifacts(
                                sessionId, ownerId, toolCallRecordId, result.artifacts());
            }
        } catch (DomainException e) {
            errorCode =
                    "sandbox_timeout".equals(e.getCode())
                            ? "skill_execution_timeout"
                            : e.getCode();
        } catch (Exception e) {
            log.error("skill_script_execution_error execution_id={}", executionId, e);
            errorCode = "skill_execution_failed";
        }

        // 尝试上传执行日志到对象存储 skill-logs/ 前缀
        String logObjectKey = null;
        String logErrorCode = null;
        if (!capturedOutput.isEmpty()) {
            String candidateKey = "skill-logs/" + runId + "/" + executionId + ".log";
            try {
                byte[] logBytes = capturedOutput.getBytes(StandardCharsets.UTF_8);
                if (logBytes.length > MAX_LOG_BYTES) {
                    byte[] sliced = new byte[MAX_LOG_BYTES];
                    System.arraycopy(logBytes, 0, sliced, 0, MAX_LOG_BYTES);
                    logBytes = sliced;
                    truncated = true;
                }
                objectStorageService.putBytes(candidateKey, logBytes, "text/plain; charset=utf-8");
                logObjectKey = candidateKey;
            } catch (Exception e) {
                log.warn("skill_log_upload_failed execution_id={}", executionId, e);
                logErrorCode = "skill_log_upload_failed";
            }
        }

        record.setStatus(finalStatus);
        record.setErrorCode(errorCode);
        record.setCleanupErrorCode(null);
        record.setLogObjectKey(logObjectKey);
        record.setLogTruncated(truncated);
        record.setLogErrorCode(logErrorCode);
        record.setResultArtifacts(savedArtifacts);
        record.setFinishedAt(Instant.now());
        executionMapper.updateById(record);

        String safeText =
                capturedOutput.length() > MAX_OUTPUT_CHARS
                        ? capturedOutput.substring(0, MAX_OUTPUT_CHARS)
                        : capturedOutput;
        return new ScriptExecutionOutcome(
                finalStatus == SkillExecutionStatus.SUCCEEDED,
                executionId,
                safeText,
                errorCode,
                savedArtifacts);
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
}
