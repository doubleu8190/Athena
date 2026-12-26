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
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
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

    private static final Logger LOGGER = LoggerFactory.getLogger(SkillScriptExecutor.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final int MAX_LOG_BYTES = SandboxModels.MAX_LOG_BYTES;
    private static final int MAX_OUTPUT_CHARS = SandboxModels.MAX_OUTPUT_CHARS;
    private static final int MAX_RESOURCE_TEXT_BYTES = 512 * 1024;
    private static final int STREAM_BUFFER_BYTES = 16 * 1024;

    private static final String SKILL_GUIDE_FILENAME = "SKILL.md";
    private static final String EXECUTION_ID_PREFIX = "skillexec";
    private static final String PARAMETERS_ROOT_PATH = "parameters";
    private static final String EMPTY_JSON_OBJECT = "{}";
    private static final String DEFAULT_PYTHON_VERSION = "3.12";
    private static final String LOG_KEY_PREFIX = "skill-logs/";
    private static final String LOG_KEY_SUFFIX = ".log";
    private static final String LOG_CONTENT_TYPE = "text/plain; charset=utf-8";

    private static final String ERROR_SKILL_NOT_FOUND = "skill_not_found";
    private static final String ERROR_RESOURCE_NOT_FOUND = "skill_resource_not_found";
    private static final String ERROR_RESOURCE_NOT_TEXT = "skill_resource_not_text";
    private static final String ERROR_STORAGE_UNAVAILABLE = "file_storage_unavailable";
    private static final String ERROR_ZIP_TOO_LARGE = "skill_zip_too_large";
    private static final String ERROR_TOOL_CONTEXT_INVALID = "tool_context_invalid";
    private static final String ERROR_SCRIPT_PATH_INVALID = "skill_script_path_invalid";
    private static final String ERROR_SCRIPT_NOT_FOUND = "skill_script_not_found";
    private static final String ERROR_ARGUMENTS_INVALID = "tool_arguments_invalid";
    private static final String ERROR_PACKAGE_MISSING = "skill_package_missing";
    private static final String ERROR_SANDBOX_TIMEOUT = "sandbox_timeout";
    private static final String ERROR_EXECUTION_TIMEOUT = "skill_execution_timeout";
    private static final String ERROR_EXECUTION_FAILED = "skill_execution_failed";
    private static final String ERROR_LOG_UPLOAD_FAILED = "skill_log_upload_failed";

    private final SkillPackageService packageService;
    private final ObjectStorageService objectStorageService;
    private final SkillExecutionMapper executionMapper;
    private final Duration executionTimeout;
    private final JsonSchemaArgumentsValidator argumentsValidator;
    private final SandboxExecutionClient sandboxExecutionClient;
    private final SandboxToolExecutor sandboxToolExecutor;

    private enum OverflowStrategy {
        TRUNCATE,
        THROW
    }

    private record PreparedExecution(
            String runId,
            String sessionId,
            String toolCallRecordId,
            SkillEntity skill,
            SkillVersionEntity version,
            String scriptPath,
            String parametersJson,
            List<String> inputFileIds,
            String ownerId) {
    }

    private record SandboxRunOutcome(
            SkillExecutionStatus status,
            String errorCode,
            String capturedOutput,
            boolean truncated,
            List<SavedArtifactInfo> savedArtifacts) {
    }

    private record LogUploadOutcome(
            String logObjectKey,
            String logErrorCode,
            boolean truncated) {
    }

    public record ScriptExecutionOutcome(
            boolean success,
            String executionId,
            String outputText,
            String errorCode,
            List<SavedArtifactInfo> artifacts) {
    }

    @Autowired
    public SkillScriptExecutor(
            SkillProperties skillProperties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            JsonSchemaArgumentsValidator argumentsValidator,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxToolExecutor sandboxToolExecutor) {
        this(
                packageService,
                objectStorageService,
                executionMapper,
                resolveTimeout(skillProperties),
                argumentsValidator,
                sandboxExecutionClient,
                sandboxToolExecutor);
    }

    public SkillScriptExecutor(
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            Duration executionTimeout,
            JsonSchemaArgumentsValidator argumentsValidator,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxToolExecutor sandboxToolExecutor) {
        this.packageService = Objects.requireNonNull(packageService, "packageService");
        this.objectStorageService = Objects.requireNonNull(objectStorageService, "objectStorageService");
        this.executionMapper = Objects.requireNonNull(executionMapper, "executionMapper");
        this.executionTimeout = Objects.requireNonNull(executionTimeout, "executionTimeout");
        this.argumentsValidator = Objects.requireNonNull(argumentsValidator, "argumentsValidator");
        this.sandboxExecutionClient = Objects.requireNonNull(sandboxExecutionClient, "sandboxExecutionClient");
        this.sandboxToolExecutor = sandboxToolExecutor;
    }

    public Duration getExecutionTimeout() {
        return executionTimeout;
    }

    public String loadSkillGuide(SkillEntity skill, SkillVersionEntity version) {
        if (skill == null || version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, ERROR_SKILL_NOT_FOUND);
        }
        return version.getGuide() != null ? version.getGuide() : "";
    }

    public String readSkillResource(
            SkillEntity skill, SkillVersionEntity version, String resourcePath) {
        if (skill == null || version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, ERROR_SKILL_NOT_FOUND);
        }
        String normalizedPath = SkillPackageService.validateMemberPath(resourcePath, false);
        if (SKILL_GUIDE_FILENAME.equals(normalizedPath)) {
            return loadSkillGuide(skill, version);
        }
        validateTextResourceMetadata(version, normalizedPath);
        return extractZipTextEntry(version.getObjectKey(), normalizedPath);
    }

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
        String normalizedScript = validateScriptExecutionRequest(
                toolCallRecordId, version, scriptPath, parameters);
        String parametersJson = serializeParameters(parameters);
        PreparedExecution execution = new PreparedExecution(
                runId,
                sessionId,
                toolCallRecordId,
                skill,
                version,
                normalizedScript,
                parametersJson,
                inputFileIds,
                ownerId);

        SkillExecutionEntity executionRecord = insertRunningExecution(execution);
        SandboxRunOutcome runOutcome = runInSandbox(executionRecord.getId(), execution);
        LogUploadOutcome logOutcome = uploadExecutionLog(
                runId, executionRecord.getId(), runOutcome.capturedOutput(), runOutcome.truncated());

        finalizeExecution(executionRecord, runOutcome, logOutcome);

        return new ScriptExecutionOutcome(
                runOutcome.status() == SkillExecutionStatus.SUCCEEDED,
                executionRecord.getId(),
                truncateOutput(runOutcome.capturedOutput()),
                runOutcome.errorCode(),
                runOutcome.savedArtifacts());
    }

    private static Duration resolveTimeout(SkillProperties properties) {
        int seconds = properties != null && properties.executionTimeoutSeconds() > 0
                ? properties.executionTimeoutSeconds()
                : SkillProperties.defaults().executionTimeoutSeconds();
        return Duration.ofSeconds(seconds);
    }

    private static void validateTextResourceMetadata(
            SkillVersionEntity version, String normalizedPath) {
        List<SkillModels.SkillPackageResourceResponse> files = version.getManifest() != null
                ? version.getManifest().files()
                : List.of();
        SkillModels.SkillPackageResourceResponse target = files.stream()
                .filter(file -> normalizedPath.equals(file.path()))
                .findFirst()
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, ERROR_RESOURCE_NOT_FOUND));
        if (!target.text()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_RESOURCE_NOT_TEXT);
        }
        if (version.getObjectKey() == null || version.getObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, ERROR_RESOURCE_NOT_FOUND);
        }
    }

    private String extractZipTextEntry(String objectKey, String normalizedPath) {
        try (InputStream packageStream = packageService.openPackageStream(objectKey);
                ZipInputStream zipStream = new ZipInputStream(packageStream, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zipStream.getNextEntry()) != null) {
                if (!entry.isDirectory() && normalizedPath.equals(entry.getName())) {
                    return readBoundedUtf8(zipStream);
                }
                zipStream.closeEntry();
            }
        } catch (DomainException exception) {
            throw exception;
        } catch (Exception exception) {
            LOGGER.warn("skill_resource_read_failed object_key={} path={}", objectKey, normalizedPath, exception);
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, ERROR_STORAGE_UNAVAILABLE);
        }
        throw new DomainException(HttpStatus.NOT_FOUND, ERROR_RESOURCE_NOT_FOUND);
    }

    private static String readBoundedUtf8(ZipInputStream zipStream) throws IOException {
        byte[] content = readBoundedBytesTruncating(zipStream, MAX_RESOURCE_TEXT_BYTES);
        return new String(content, StandardCharsets.UTF_8);
    }

    private static byte[] readBoundedBytesTruncating(InputStream inputStream, long maxBytes) throws IOException {
        return readBoundedBytes(inputStream, maxBytes, OverflowStrategy.TRUNCATE);
    }

    private static byte[] readBoundedBytesStrict(InputStream inputStream, long maxBytes) throws IOException {
        return readBoundedBytes(inputStream, maxBytes, OverflowStrategy.THROW);
    }

    private static byte[] readBoundedBytes(
            InputStream inputStream, long maxBytes, OverflowStrategy overflowStrategy) throws IOException {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        long totalBytes = 0L;
        int bytesRead;
        while ((bytesRead = inputStream.read(buffer)) != -1) {
            totalBytes += bytesRead;
            if (totalBytes > maxBytes) {
                if (overflowStrategy == OverflowStrategy.THROW) {
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_ZIP_TOO_LARGE);
                }
                break;
            }
            outputStream.write(buffer, 0, bytesRead);
        }
        return outputStream.toByteArray();
    }

    private String validateScriptExecutionRequest(
            String toolCallRecordId,
            SkillVersionEntity version,
            String scriptPath,
            Map<String, Object> parameters) {
        if (toolCallRecordId == null || toolCallRecordId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_TOOL_CONTEXT_INVALID);
        }
        String normalizedScript = SkillPackageService.validateMemberPath(scriptPath, false);
        if (!SandboxModels.isSupportedScriptPath(normalizedScript)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_SCRIPT_PATH_INVALID);
        }
        List<SkillModels.SkillScriptResponse> scripts = version.getManifest() != null
                ? version.getManifest().scripts()
                : List.of();
        SkillModels.SkillScriptResponse scriptDefinition = scripts.stream()
                .filter(script -> normalizedScript.equals(script.path()))
                .findFirst()
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, ERROR_SCRIPT_NOT_FOUND));
        if (scriptDefinition.parameters() != null && !scriptDefinition.parameters().isEmpty()) {
            ValidationOutcome validation = argumentsValidator.validateMapArguments(
                    parameters, scriptDefinition.parameters(), PARAMETERS_ROOT_PATH);
            if (!validation.valid()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_ARGUMENTS_INVALID);
            }
        }
        if (version.getObjectKey() == null || version.getObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ERROR_PACKAGE_MISSING);
        }
        return normalizedScript;
    }

    private SkillExecutionEntity insertRunningExecution(PreparedExecution execution) {
        Instant now = Instant.now();
        SkillExecutionEntity record = new SkillExecutionEntity();
        record.setId(Ids.newId(EXECUTION_ID_PREFIX));
        record.setRunId(execution.runId());
        record.setSessionId(execution.sessionId());
        record.setToolCallId(execution.toolCallRecordId());
        record.setSkillId(execution.skill().getId());
        record.setSkillVersionId(execution.version().getId());
        record.setScriptPath(execution.scriptPath());
        record.setInputFileIds(execution.inputFileIds() != null ? execution.inputFileIds() : List.of());
        record.setParametersSha256(
                MarkdownSkillParser.sha256Hex(execution.parametersJson().getBytes(StandardCharsets.UTF_8)));
        record.setPythonVersion(resolvePythonVersion(execution.version()));
        record.setDependencyCheck(
                execution.version().getDependencyCheck() != null
                        ? execution.version().getDependencyCheck()
                        : SkillDependencyCheckResponse.defaultSatisfied(now));
        record.setStatus(SkillExecutionStatus.RUNNING);
        record.setLogTruncated(false);
        record.setResultArtifacts(List.of());
        record.setCreatedAt(now);
        executionMapper.insert(record);
        return record;
    }

    private SandboxRunOutcome runInSandbox(String executionId, PreparedExecution execution) {
        boolean hasWorkspace = sandboxToolExecutor != null
                && execution.ownerId() != null
                && !execution.ownerId().isBlank();
        try {
            byte[] packageZipBytes = readPackageBytes(execution.version().getObjectKey());
            List<SandboxInputFile> mountedInputs = hasWorkspace
                    ? sandboxToolExecutor.loadInputFiles(
                            execution.sessionId(), execution.ownerId(), execution.inputFileIds())
                    : List.of();
            SandboxExecutionRequest request = new SandboxExecutionRequest(
                    executionId,
                    SandboxModels.inferRuntimeFromPath(execution.scriptPath()),
                    execution.scriptPath(),
                    packageZipBytes,
                    null,
                    execution.parametersJson(),
                    executionTimeout,
                    mountedInputs);

            SandboxExecutionResult result = sandboxExecutionClient.execute(request);
            return buildSandboxRunOutcome(execution, result, hasWorkspace);
        } catch (DomainException exception) {
            String errorCode = ERROR_SANDBOX_TIMEOUT.equals(exception.getCode())
                    ? ERROR_EXECUTION_TIMEOUT
                    : exception.getCode();
            return new SandboxRunOutcome(SkillExecutionStatus.FAILED, errorCode, "", false, List.of());
        } catch (Exception exception) {
            LOGGER.error("skill_script_execution_error execution_id={}", executionId, exception);
            return new SandboxRunOutcome(
                    SkillExecutionStatus.FAILED, ERROR_EXECUTION_FAILED, "", false, List.of());
        }
    }

    private SandboxRunOutcome buildSandboxRunOutcome(
            PreparedExecution execution,
            SandboxExecutionResult result,
            boolean hasWorkspace) {
        String capturedOutput = result.output() != null ? result.output() : "";
        SkillExecutionStatus finalStatus = SkillExecutionStatus.FAILED;
        String errorCode = null;
        if (result.timedOut()) {
            errorCode = ERROR_EXECUTION_TIMEOUT;
        } else if (result.exitCode() != 0) {
            errorCode = ERROR_EXECUTION_FAILED;
        } else {
            finalStatus = SkillExecutionStatus.SUCCEEDED;
        }

        List<SavedArtifactInfo> savedArtifacts = List.of();
        if (hasWorkspace && result.artifacts() != null && !result.artifacts().isEmpty()) {
            savedArtifacts = sandboxToolExecutor.persistArtifacts(
                    execution.sessionId(),
                    execution.ownerId(),
                    execution.toolCallRecordId(),
                    result.artifacts());
        }
        return new SandboxRunOutcome(finalStatus, errorCode, capturedOutput, result.truncated(), savedArtifacts);
    }

    private LogUploadOutcome uploadExecutionLog(
            String runId, String executionId, String capturedOutput, boolean initialTruncated) {
        if (capturedOutput.isEmpty()) {
            return new LogUploadOutcome(null, null, initialTruncated);
        }
        String candidateKey = LOG_KEY_PREFIX + runId + "/" + executionId + LOG_KEY_SUFFIX;
        boolean truncated = initialTruncated;
        try {
            byte[] logBytes = capturedOutput.getBytes(StandardCharsets.UTF_8);
            if (logBytes.length > MAX_LOG_BYTES) {
                logBytes = Arrays.copyOf(logBytes, MAX_LOG_BYTES);
                truncated = true;
            }
            objectStorageService.putBytes(candidateKey, logBytes, LOG_CONTENT_TYPE);
            return new LogUploadOutcome(candidateKey, null, truncated);
        } catch (Exception exception) {
            LOGGER.warn("skill_log_upload_failed execution_id={}", executionId, exception);
            return new LogUploadOutcome(null, ERROR_LOG_UPLOAD_FAILED, truncated);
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
        } catch (JsonProcessingException exception) {
            LOGGER.warn("skill_script_parameters_serialize_failed", exception);
            return EMPTY_JSON_OBJECT;
        }
    }

    private static String resolvePythonVersion(SkillVersionEntity version) {
        return Optional.ofNullable(version.getDependencyCheck())
                .map(SkillDependencyCheckResponse::pythonVersion)
                .filter(pythonVersion -> !pythonVersion.isBlank())
                .orElse(DEFAULT_PYTHON_VERSION);
    }

    private static String truncateOutput(String capturedOutput) {
        return capturedOutput.length() > MAX_OUTPUT_CHARS
                ? capturedOutput.substring(0, MAX_OUTPUT_CHARS)
                : capturedOutput;
    }

    private byte[] readPackageBytes(String objectKey) throws IOException {
        try (InputStream packageStream = packageService.openPackageStream(objectKey)) {
            return readBoundedBytesStrict(packageStream, SkillModels.MAX_PACKAGE_ZIP_BYTES);
        }
    }
}
