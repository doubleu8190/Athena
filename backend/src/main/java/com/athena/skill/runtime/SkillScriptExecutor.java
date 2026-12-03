package com.athena.skill.runtime;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.model.SkillModels;

/**
 * 技能脚本受控沙箱执行器与技能包文本资源读取器。
 */
@Service
public class SkillScriptExecutor {

    private static final Logger log = LoggerFactory.getLogger(SkillScriptExecutor.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    private static final int MAX_LOG_BYTES = 512 * 1024;
    private static final int MAX_OUTPUT_CHARS = 32_000;
    private static final int MAX_RESOURCE_TEXT_BYTES = 512 * 1024;

    private final AthenaProperties properties;
    private final SkillPackageService packageService;
    private final ObjectStorageService objectStorageService;
    private final SkillExecutionMapper executionMapper;
    private final Duration executionTimeout;
    private final ToolArgumentsValidator argumentsValidator;

    @Autowired
    public SkillScriptExecutor(
            AthenaProperties properties,
            SkillPackageService packageService,
            ObjectStorageService objectStorageService,
            SkillExecutionMapper executionMapper,
            ToolArgumentsValidator argumentsValidator) {
        this(
                properties,
                packageService,
                objectStorageService,
                executionMapper,
                DEFAULT_TIMEOUT,
                argumentsValidator);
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
        this.properties = properties;
        this.packageService = packageService;
        this.objectStorageService = objectStorageService;
        this.executionMapper = executionMapper;
        this.executionTimeout = executionTimeout != null ? executionTimeout : DEFAULT_TIMEOUT;
        this.argumentsValidator =
                Objects.requireNonNullElseGet(argumentsValidator, ToolArgumentsValidator::new);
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
                SkillModels.extractFiles(version.getManifest());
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
            String errorCode) {}

    /**
     * 在隔离临时目录解压技能包并通过受控 Python 解释器执行指定脚本，落库 skill_executions 记录。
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
        if (toolCallRecordId == null || toolCallRecordId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "tool_context_invalid");
        }
        String normalizedScript = SkillPackageService.validateMemberPath(scriptPath, false);
        if (!normalizedScript.startsWith("scripts/") || !normalizedScript.endsWith(".py")) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "skill_script_path_invalid");
        }
        SkillModels.SkillScriptResponse scriptDef =
                SkillModels.extractScripts(version.getManifest()).stream()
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
        String pythonExec = resolvePythonExecutable();
        String pythonVersion =
                version.getDependencyCheck() != null
                                && version.getDependencyCheck().get("python_version")
                                        instanceof String pv
                        ? pv
                        : "3.12";

        String executionId = Ids.newId("skillexec");
        Instant now = Instant.now();
        SkillExecutionEntity record = new SkillExecutionEntity();
        record.setId(executionId);
        record.setRunId(runId);
        record.setSessionId(sessionId);
        record.setToolCallRecordId(toolCallRecordId);
        record.setSkillId(skill.getId());
        record.setSkillVersionId(version.getId());
        record.setScriptPath(normalizedScript);
        record.setInputFileIds(inputFileIds != null ? inputFileIds : List.of());
        record.setParametersSha256(paramsSha256);
        record.setPythonVersion(pythonVersion);
        record.setDependencyCheck(
                version.getDependencyCheck() != null ? version.getDependencyCheck() : Map.of());
        record.setStatus("running");
        record.setLogTruncated(false);
        record.setResultArtifacts(List.of());
        record.setCreatedAt(now);
        executionMapper.insert(record);

        Path workDir = null;
        String finalStatus = "failed";
        String errorCode = null;
        String cleanupErrorCode = null;
        String capturedOutput = "";
        boolean truncated = false;

        try {
            workDir = createIsolatedWorkDir(executionId);
            extractPackageToDir(version.getObjectKey(), workDir);
            Path scriptFile = workDir.resolve(normalizedScript).normalize();
            if (!scriptFile.startsWith(workDir) || !Files.isRegularFile(scriptFile)) {
                errorCode = "skill_script_missing";
            } else {
                ProcessResult procResult =
                        runPythonProcess(pythonExec, workDir, scriptFile, paramsJson);
                capturedOutput = procResult.output();
                truncated = procResult.truncated();
                if (procResult.timedOut()) {
                    errorCode = "skill_execution_timeout";
                } else if (procResult.exitCode() != 0) {
                    errorCode = "skill_execution_failed";
                } else {
                    finalStatus = "succeeded";
                }
            }
        } catch (DomainException e) {
            errorCode = e.getCode();
        } catch (Exception e) {
            log.error("skill_script_execution_error execution_id={}", executionId, e);
            errorCode = "skill_execution_failed";
        } finally {
            if (workDir != null) {
                try {
                    deleteDirectoryRecursively(workDir);
                } catch (IOException cleanupEx) {
                    log.warn("skill_temp_cleanup_failed work_dir={}", workDir, cleanupEx);
                    cleanupErrorCode = "skill_temp_cleanup_failed";
                }
            }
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
        record.setCleanupErrorCode(cleanupErrorCode);
        record.setLogObjectKey(logObjectKey);
        record.setLogTruncated(truncated);
        record.setLogErrorCode(logErrorCode);
        record.setFinishedAt(Instant.now());
        executionMapper.updateById(record);

        String safeText =
                capturedOutput.length() > MAX_OUTPUT_CHARS
                        ? capturedOutput.substring(0, MAX_OUTPUT_CHARS)
                        : capturedOutput;
        return new ScriptExecutionOutcome(
                "succeeded".equals(finalStatus), executionId, safeText, errorCode);
    }

    private Path createIsolatedWorkDir(String executionId) throws IOException {
        String configuredRoot =
                properties.getSkill() != null ? properties.getSkill().getTempRoot() : null;
        Path baseRoot =
                (configuredRoot != null && !configuredRoot.isBlank())
                        ? Path.of(configuredRoot.trim())
                        : Path.of(System.getProperty("java.io.tmpdir"), "athena-skill-runtime");
        Files.createDirectories(baseRoot);
        return Files.createTempDirectory(baseRoot, executionId + "_");
    }

    private void extractPackageToDir(String objectKey, Path targetDir) throws IOException {
        try (InputStream pkgStream = packageService.openPackageStream(objectKey);
                ZipInputStream zis = new ZipInputStream(pkgStream, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String safeRelative =
                        SkillPackageService.validateMemberPath(entry.getName(), entry.isDirectory());
                if (safeRelative.isEmpty() || entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                Path resolved = targetDir.resolve(safeRelative).normalize();
                if (!resolved.startsWith(targetDir)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "skill_zip_path_invalid");
                }
                Files.createDirectories(resolved.getParent());
                Files.copy(zis, resolved);
                zis.closeEntry();
            }
        }
    }

    private record ProcessResult(int exitCode, boolean timedOut, String output, boolean truncated) {}

    private ProcessResult runPythonProcess(
            String pythonExec, Path workDir, Path scriptFile, String paramsJson)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(pythonExec, scriptFile.toString());
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);

        // 严禁透传宿主 ATHENA_* 密钥，仅注入受控最小环境变量
        Map<String, String> env = pb.environment();
        String pathEnv = env.get("PATH");
        env.clear();
        if (pathEnv != null) {
            env.put("PATH", pathEnv);
        }
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("ATHENA_SKILL_WORK_DIR", workDir.toString());
        env.put("ATHENA_SKILL_PARAMETERS", paramsJson);

        Process process = pb.start();
        ByteArrayOutputStream outputBuf = new ByteArrayOutputStream();
        AtomicBoolean truncated = new AtomicBoolean(false);

        // 使用独立守护线程异步读取 stdout，避免同步 read 阻塞导致 waitFor 超时保护失效
        Thread readerThread =
                new Thread(
                        () -> {
                            try (InputStream stdout = process.getInputStream()) {
                                byte[] buf = new byte[8192];
                                int read;
                                while ((read = stdout.read(buf)) != -1) {
                                    if (outputBuf.size() < MAX_LOG_BYTES) {
                                        int allowed =
                                                Math.min(read, MAX_LOG_BYTES - outputBuf.size());
                                        outputBuf.write(buf, 0, allowed);
                                        if (allowed < read) {
                                            truncated.set(true);
                                        }
                                    } else {
                                        truncated.set(true);
                                    }
                                }
                            } catch (IOException ignored) {
                                // 子进程超时销毁时管道关闭，属预期行为
                            }
                        },
                        "athena-skill-stdout-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        boolean finished =
                process.waitFor(Math.max(1L, executionTimeout.toMillis()), TimeUnit.MILLISECONDS);
        if (!finished) {
            // 超时先强杀子进程（关闭 stdout 管道解除读取线程阻塞），再等待读取线程汇总
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            readerThread.join(2000);
            return new ProcessResult(
                    -1,
                    true,
                    outputBuf.toString(StandardCharsets.UTF_8),
                    truncated.get());
        }
        readerThread.join(2000);
        return new ProcessResult(
                process.exitValue(),
                false,
                outputBuf.toString(StandardCharsets.UTF_8),
                truncated.get());
    }

    private String resolvePythonExecutable() {
        String configured =
                properties.getSkill() != null ? properties.getSkill().getPythonExecutable() : null;
        return (configured != null && !configured.isBlank()) ? configured.trim() : "python3";
    }

    private static void deleteDirectoryRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }
}
