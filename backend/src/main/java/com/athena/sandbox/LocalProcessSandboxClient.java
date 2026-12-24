package com.athena.sandbox;

import com.athena.common.ArchivePaths;
import com.athena.common.CommonUtils;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * 本地子进程沙盒执行器（仅用于本地开发与单元测试；生产环境由护栏强制切换至远程隔离容器沙盒）。
 */
public class LocalProcessSandboxClient implements SandboxExecutionClient {

    private static final Logger log = LoggerFactory.getLogger(LocalProcessSandboxClient.class);

    private final SandboxProperties sandboxProperties;
    private final SkillProperties skillProperties;
    private final Duration defaultTimeoutOverride;

    public LocalProcessSandboxClient(
            SandboxProperties sandboxProperties, SkillProperties skillProperties) {
        this(sandboxProperties, skillProperties, null);
    }

    public LocalProcessSandboxClient(
            SandboxProperties sandboxProperties,
            SkillProperties skillProperties,
            Duration defaultTimeoutOverride) {
        this.sandboxProperties = sandboxProperties;
        this.skillProperties = skillProperties;
        this.defaultTimeoutOverride = defaultTimeoutOverride;
    }

    @Override
    public boolean isRemote() {
        return false;
    }

    @Override
    public boolean isIsolatedRuntimeAvailable() {
        return false;
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request) {
        return execute(request, ExecutionControl.NONE);
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request, ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        if (effectiveControl.isCancelled()) {
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
        }
        ValidatedRequest validated = validateRequest(request);
        Duration effectiveTimeout = resolveEffectiveTimeout(request.timeout());
        Path workDir = null;
        try {
            workDir = createIsolatedWorkDir(validated.executionId());
            Path inputsDir = workDir.resolve("inputs");
            Path outputsDir = workDir.resolve("outputs");
            Files.createDirectories(inputsDir);
            Files.createDirectories(outputsDir);

            String effectiveEntrypoint = prepareEntrypoint(request, validated.runtime(), validated.hasPackage(),
                    workDir);
            writeInputFiles(request.inputFiles(), inputsDir);

            String paramsJson = resolveParamsJson(request.parametersJson());
            Files.writeString(workDir.resolve("params.json"), paramsJson, StandardCharsets.UTF_8);

            Path scriptFile = resolveEntrypointFile(workDir, effectiveEntrypoint);
            String executable = resolveExecutable(validated.runtime(), effectiveEntrypoint);
            ProcessResult procResult = runProcess(
                    executable, workDir, scriptFile, paramsJson, effectiveTimeout, effectiveControl);
            if (effectiveControl.isCancelled()) {
                throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
            }
            ArtifactCollectionResult collected = collectArtifacts(outputsDir);
            return new SandboxExecutionResult(
                    procResult.exitCode(),
                    procResult.timedOut(),
                    procResult.output(),
                    procResult.truncated(),
                    collected.artifacts(),
                    collected.truncated(),
                    List.of());
        } catch (DomainException e) {
            throw e;
        } catch (InterruptedException e) {
            if (effectiveControl.isCancelled()) {
                throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
            }
            Thread.currentThread().interrupt();
            log.error("local_sandbox_execution_interrupted execution_id={}", validated.executionId(), e);
            throw new DomainException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "skill_execution_failed");
        } catch (Exception e) {
            if (effectiveControl.isCancelled()) {
                throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
            }
            log.error("local_sandbox_execution_error execution_id={}", validated.executionId(), e);
            throw new DomainException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "skill_execution_failed");
        } finally {
            cleanupWorkDirQuietly(workDir);
        }
    }

    private record ValidatedRequest(String executionId, String runtime, boolean hasPackage) {
    }

    private static ValidatedRequest validateRequest(SandboxExecutionRequest request) {
        if (request == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        String executionId = CommonUtils.trimToNull(request.executionId());
        if (executionId == null) {
            executionId = "sbxexec_local";
        }
        String runtime = SandboxModels.normalizeRuntime(request.runtime());
        boolean hasPackage = request.packageZipBytes() != null && request.packageZipBytes().length > 0;
        boolean hasInline = request.inlineScript() != null && !request.inlineScript().isEmpty();
        if (hasPackage == hasInline) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        return new ValidatedRequest(executionId, runtime, hasPackage);
    }

    private String prepareEntrypoint(
            SandboxExecutionRequest request, String runtime, boolean hasPackage, Path workDir)
            throws IOException {
        if (hasPackage) {
            String entry = ArchivePaths.validateMemberPath(request.entrypoint(), false);
            extractPackageToDir(request.packageZipBytes(), workDir);
            return entry;
        }
        String inlineEntry = SandboxModels.inlineScriptFilename(runtime);
        Path inlinePath = workDir.resolve(inlineEntry).normalize();
        if (!inlinePath.startsWith(workDir)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        Files.createDirectories(inlinePath.getParent());
        Files.writeString(inlinePath, request.inlineScript(), StandardCharsets.UTF_8);
        return inlineEntry;
    }

    private static void writeInputFiles(List<SandboxInputFile> inputFiles, Path inputsDir)
            throws IOException {
        if (inputFiles == null || inputFiles.isEmpty()) {
            return;
        }
        Set<String> allocatedInputNames = new HashSet<>();
        Map<String, Integer> nextInputSuffix = new LinkedHashMap<>();
        for (SandboxInputFile input : inputFiles) {
            if (input == null || input.filename() == null || input.content() == null) {
                continue;
            }
            String safeName = SandboxModels.dedupeFilename(
                    SandboxModels.sanitizeFlatFilename(input.filename(), false),
                    allocatedInputNames,
                    nextInputSuffix);
            Path dest = inputsDir.resolve(safeName).normalize();
            if (!dest.startsWith(inputsDir)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
            }
            Files.write(dest, input.content());
        }
    }

    private static String resolveParamsJson(String rawParamsJson) {
        return CommonUtils.isBlank(rawParamsJson) ? "{}" : rawParamsJson;
    }

    private static Path resolveEntrypointFile(Path workDir, String effectiveEntrypoint) {
        Path scriptFile = workDir.resolve(effectiveEntrypoint).normalize();
        if (!scriptFile.startsWith(workDir) || !Files.isRegularFile(scriptFile)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_script_missing");
        }
        return scriptFile;
    }

    private Duration resolveEffectiveTimeout(Duration requested) {
        if (SandboxModels.isPositiveDuration(requested)) {
            return requested;
        }
        if (SandboxModels.isPositiveDuration(defaultTimeoutOverride)) {
            return defaultTimeoutOverride;
        }
        int configuredSec = sandboxProperties.timeoutSeconds();
        if (configuredSec <= 0) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_timeout_invalid");
        }
        return Duration.ofSeconds(configuredSec);
    }

    private Path createIsolatedWorkDir(String executionId) throws IOException {
        String configuredRoot = CommonUtils.trimToNull(skillProperties.tempRoot());
        Path baseRoot = configuredRoot != null
                ? Path.of(configuredRoot)
                : Path.of(System.getProperty("java.io.tmpdir"), "athena-skill-runtime");
        Files.createDirectories(baseRoot);
        return Files.createTempDirectory(baseRoot, executionId + "_");
    }

    private void extractPackageToDir(byte[] zipBytes, Path targetDir) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String safeRelative = ArchivePaths.validateMemberPath(entry.getName(), entry.isDirectory());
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

    private record ProcessResult(int exitCode, boolean timedOut, String output, boolean truncated) {
    }

    private ProcessResult runProcess(
            String executable,
            Path workDir,
            Path scriptFile,
            String paramsJson,
            Duration timeout,
            ExecutionControl control)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(executable, scriptFile.toString());
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        configureIsolatedEnvironment(pb.environment(), workDir, paramsJson);

        Process process = pb.start();
        ByteArrayOutputStream outputBuf = new ByteArrayOutputStream();
        AtomicBoolean truncated = new AtomicBoolean(false);
        Thread readerThread = startOutputReader(process, outputBuf, truncated);

        boolean finished;
        try (AutoCloseable cancelGuard = control.bind(process::destroyForcibly)) {
            finished = process.waitFor(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            readerThread.join(2000);
            throw e;
        } catch (Exception e) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            readerThread.join(2000);
            throw new IOException("sandbox process execution failed", e);
        }
        if (!finished || control.isCancelled()) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            readerThread.join(2000);
            return new ProcessResult(
                    -1,
                    !control.isCancelled(),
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

    private static void configureIsolatedEnvironment(
            Map<String, String> env, Path workDir, String paramsJson) {
        // 严禁透传宿主 ATHENA_* 密钥，仅注入受控最小环境变量
        String pathEnv = env.get("PATH");
        String tmpDirEnv = env.get("TMPDIR");
        String effectiveTmp = tmpDirEnv != null && !tmpDirEnv.isBlank() ? tmpDirEnv : "/tmp";
        env.clear();
        if (pathEnv != null) {
            env.put("PATH", pathEnv);
        }
        env.put("HOME", effectiveTmp);
        env.put("TMPDIR", effectiveTmp);
        env.put("MPLBACKEND", "Agg");
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("ATHENA_SKILL_WORK_DIR", workDir.toString());
        env.put("ATHENA_SANDBOX_PARAMS_FILE", workDir.resolve("params.json").toString());
        env.put("ATHENA_SANDBOX_INPUT_DIR", workDir.resolve("inputs").toString());
        env.put("ATHENA_SANDBOX_OUTPUT_DIR", workDir.resolve("outputs").toString());
        env.put("ATHENA_SKILL_PARAMETERS", paramsJson);
    }

    private static Thread startOutputReader(
            Process process, ByteArrayOutputStream outputBuf, AtomicBoolean truncated) {
        Thread readerThread = new Thread(
                () -> drainBoundedOutput(process.getInputStream(), outputBuf, truncated),
                "athena-sandbox-stdout-reader");
        readerThread.setDaemon(true);
        readerThread.start();
        return readerThread;
    }

    private static void drainBoundedOutput(
            InputStream stdout, ByteArrayOutputStream outputBuf, AtomicBoolean truncated) {
        try (InputStream in = stdout) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) != -1) {
                int remaining = SandboxModels.MAX_LOG_BYTES - outputBuf.size();
                if (remaining <= 0) {
                    truncated.set(true);
                    continue;
                }
                int allowed = Math.min(read, remaining);
                outputBuf.write(buf, 0, allowed);
                if (allowed < read) {
                    truncated.set(true);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private record ArtifactCollectionResult(
            List<SandboxArtifactFile> artifacts, boolean truncated) {
    }

    private ArtifactCollectionResult collectArtifacts(Path outputsDir) throws IOException {
        if (!Files.isDirectory(outputsDir)) {
            return new ArtifactCollectionResult(List.of(), false);
        }
        int maxFiles = sandboxProperties.maxArtifacts();
        long maxSingleBytes = sandboxProperties.maxArtifactBytes();
        long maxTotalBytes = sandboxProperties.maxArtifactsTotalBytes();
        List<SandboxArtifactFile> result = new ArrayList<>();
        boolean truncated = false;
        Set<String> allocatedNames = new HashSet<>();
        Map<String, Integer> nextSuffix = new LinkedHashMap<>();
        long totalBytes = 0L;

        for (Path p : listSortedCandidates(outputsDir)) {
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (result.size() >= maxFiles) {
                truncated = true;
                break;
            }
            long size = Files.size(p);
            if (size > maxSingleBytes || totalBytes + size > maxTotalBytes) {
                truncated = true;
                continue;
            }
            String rel = outputsDir.relativize(p).toString().replace('\\', '/');
            String flat = SandboxModels.sanitizeFlatFilename(rel.replace('/', '_'), false);
            String unique = SandboxModels.dedupeFilename(flat, allocatedNames, nextSuffix);
            byte[] bytes = Files.readAllBytes(p);
            totalBytes += bytes.length;
            result.add(new SandboxArtifactFile(unique, bytes, bytes.length));
        }
        return new ArtifactCollectionResult(List.copyOf(result), truncated);
    }

    private static List<Path> listSortedCandidates(Path outputsDir) throws IOException {
        try (Stream<Path> walk = Files.walk(outputsDir)) {
            return walk.filter(p -> !p.equals(outputsDir))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
    }

    private String resolveExecutable(String runtime, String entrypoint) {
        String effectiveRuntime = "auto".equals(runtime)
                ? SandboxModels.inferRuntimeFromPath(entrypoint)
                : runtime;
        return switch (effectiveRuntime) {
            case "python" -> resolvePythonExecutable();
            case "node" -> "node";
            case "sh" -> "sh";
            default -> "bash";
        };
    }

    private String resolvePythonExecutable() {
        String configured = CommonUtils.trimToNull(skillProperties.pythonExecutable());
        return configured != null ? configured : "python3";
    }

    private static void cleanupWorkDirQuietly(Path workDir) {
        if (workDir == null) {
            return;
        }
        try {
            deleteDirectoryRecursively(workDir);
        } catch (IOException cleanupEx) {
            log.warn("skill_temp_cleanup_failed work_dir={}", workDir, cleanupEx);
        }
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
