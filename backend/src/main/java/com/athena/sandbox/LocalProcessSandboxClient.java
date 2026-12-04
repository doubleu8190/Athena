package com.athena.sandbox;

import com.athena.config.AthenaProperties;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.skill.runtime.SkillPackageService;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

    private final AthenaProperties properties;
    private final Duration defaultTimeoutOverride;

    public LocalProcessSandboxClient(AthenaProperties properties) {
        this(properties, null);
    }

    public LocalProcessSandboxClient(AthenaProperties properties, Duration defaultTimeoutOverride) {
        this.properties = properties != null ? properties : new AthenaProperties();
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
        if (request == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        String executionId =
                request.executionId() != null && !request.executionId().isBlank()
                        ? request.executionId().trim()
                        : "sbxexec_local";
        String runtime = SandboxModels.normalizeRuntime(request.runtime());
        boolean hasPackage =
                request.packageZipBytes() != null && request.packageZipBytes().length > 0;
        boolean hasInline =
                request.inlineScript() != null && !request.inlineScript().isEmpty();
        if (hasPackage == hasInline) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }

        Duration effectiveTimeout = resolveEffectiveTimeout(request.timeout());
        Path workDir = null;
        try {
            workDir = createIsolatedWorkDir(executionId);
            Path inputsDir = workDir.resolve("inputs");
            Path outputsDir = workDir.resolve("outputs");
            Files.createDirectories(inputsDir);
            Files.createDirectories(outputsDir);

            String effectiveEntrypoint;
            if (hasPackage) {
                effectiveEntrypoint =
                        SkillPackageService.validateMemberPath(request.entrypoint(), false);
                extractPackageToDir(request.packageZipBytes(), workDir);
            } else {
                effectiveEntrypoint = SandboxModels.inlineScriptFilename(runtime);
                Path inlinePath = workDir.resolve(effectiveEntrypoint).normalize();
                if (!inlinePath.startsWith(workDir)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
                }
                Files.createDirectories(inlinePath.getParent());
                Files.writeString(inlinePath, request.inlineScript(), StandardCharsets.UTF_8);
            }

            if (request.inputFiles() != null) {
                java.util.Set<String> allocatedInputNames = new java.util.HashSet<>();
                Map<String, Integer> nextInputSuffix = new LinkedHashMap<>();
                for (SandboxInputFile input : request.inputFiles()) {
                    if (input == null || input.filename() == null || input.content() == null) {
                        continue;
                    }
                    String safeName =
                            dedupeFilename(
                                    sanitizeFlatFilename(input.filename()),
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

            String paramsJson =
                    request.parametersJson() != null && !request.parametersJson().isBlank()
                            ? request.parametersJson()
                            : "{}";
            Files.writeString(workDir.resolve("params.json"), paramsJson, StandardCharsets.UTF_8);

            Path scriptFile = workDir.resolve(effectiveEntrypoint).normalize();
            if (!scriptFile.startsWith(workDir) || !Files.isRegularFile(scriptFile)) {
                throw new DomainException(HttpStatus.NOT_FOUND, "skill_script_missing");
            }

            String executable = resolveExecutable(runtime, effectiveEntrypoint);
            ProcessResult procResult =
                    runProcess(executable, workDir, scriptFile, paramsJson, effectiveTimeout);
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
        } catch (Exception e) {
            log.error("local_sandbox_execution_error execution_id={}", executionId, e);
            throw new DomainException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "skill_execution_failed");
        } finally {
            if (workDir != null) {
                try {
                    deleteDirectoryRecursively(workDir);
                } catch (IOException cleanupEx) {
                    log.warn("skill_temp_cleanup_failed work_dir={}", workDir, cleanupEx);
                }
            }
        }
    }

    private Duration resolveEffectiveTimeout(Duration requested) {
        if (requested != null && !requested.isZero() && !requested.isNegative()) {
            return requested;
        }
        if (defaultTimeoutOverride != null
                && !defaultTimeoutOverride.isZero()
                && !defaultTimeoutOverride.isNegative()) {
            return defaultTimeoutOverride;
        }
        int configuredSec =
                properties.getSandbox() != null ? properties.getSandbox().getTimeoutSeconds() : 60;
        return configuredSec > 0 ? Duration.ofSeconds(configuredSec) : DEFAULT_TIMEOUT;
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

    private void extractPackageToDir(byte[] zipBytes, Path targetDir) throws IOException {
        try (ZipInputStream zis =
                new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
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

    private ProcessResult runProcess(
            String executable,
            Path workDir,
            Path scriptFile,
            String paramsJson,
            Duration timeout)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(executable, scriptFile.toString());
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);

        // 严禁透传宿主 ATHENA_* 密钥，仅注入受控最小环境变量
        Map<String, String> env = pb.environment();
        String pathEnv = env.get("PATH");
        String tmpDirEnv = env.get("TMPDIR");
        env.clear();
        if (pathEnv != null) {
            env.put("PATH", pathEnv);
        }
        env.put("HOME", tmpDirEnv != null && !tmpDirEnv.isBlank() ? tmpDirEnv : "/tmp");
        env.put("TMPDIR", tmpDirEnv != null && !tmpDirEnv.isBlank() ? tmpDirEnv : "/tmp");
        env.put("MPLBACKEND", "Agg");
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("ATHENA_SKILL_WORK_DIR", workDir.toString());
        env.put("ATHENA_SANDBOX_PARAMS_FILE", workDir.resolve("params.json").toString());
        env.put("ATHENA_SANDBOX_INPUT_DIR", workDir.resolve("inputs").toString());
        env.put("ATHENA_SANDBOX_OUTPUT_DIR", workDir.resolve("outputs").toString());
        env.put("ATHENA_SKILL_PARAMETERS", paramsJson);

        Process process = pb.start();
        ByteArrayOutputStream outputBuf = new ByteArrayOutputStream();
        AtomicBoolean truncated = new AtomicBoolean(false);

        Thread readerThread =
                new Thread(
                        () -> {
                            try (InputStream stdout = process.getInputStream()) {
                                byte[] buf = new byte[8192];
                                int read;
                                while ((read = stdout.read(buf)) != -1) {
                                    if (outputBuf.size() < SandboxModels.MAX_LOG_BYTES) {
                                        int allowed =
                                                Math.min(
                                                        read,
                                                        SandboxModels.MAX_LOG_BYTES
                                                                - outputBuf.size());
                                        outputBuf.write(buf, 0, allowed);
                                        if (allowed < read) {
                                            truncated.set(true);
                                        }
                                    } else {
                                        truncated.set(true);
                                    }
                                }
                            } catch (IOException ignored) {
                            }
                        },
                        "athena-sandbox-stdout-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        boolean finished =
                process.waitFor(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        if (!finished) {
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

    private record ArtifactCollectionResult(
            List<SandboxArtifactFile> artifacts, boolean truncated) {}

    private ArtifactCollectionResult collectArtifacts(Path outputsDir) throws IOException {
        if (!Files.isDirectory(outputsDir)) {
            return new ArtifactCollectionResult(List.of(), false);
        }
        int maxFiles =
                properties.getSandbox() != null ? properties.getSandbox().getMaxArtifacts() : 10;
        long maxSingleBytes =
                properties.getSandbox() != null
                        ? properties.getSandbox().getMaxArtifactBytes()
                        : 20L * 1024 * 1024;
        long maxTotalBytes =
                properties.getSandbox() != null
                        ? properties.getSandbox().getMaxArtifactsTotalBytes()
                        : 50L * 1024 * 1024;
        List<SandboxArtifactFile> result = new ArrayList<>();
        boolean truncated = false;
        java.util.Set<String> allocatedNames = new java.util.HashSet<>();
        Map<String, Integer> nextSuffix = new LinkedHashMap<>();
        long totalBytes = 0L;

        List<Path> candidates;
        try (Stream<Path> walk = Files.walk(outputsDir)) {
            candidates =
                    walk.filter(p -> !p.equals(outputsDir))
                            .sorted(Comparator.comparing(Path::toString))
                            .toList();
        }
        for (Path p : candidates) {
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
            String flat = sanitizeFlatFilename(rel.replace('/', '_'));
            String unique = dedupeFilename(flat, allocatedNames, nextSuffix);
            byte[] bytes = Files.readAllBytes(p);
            totalBytes += bytes.length;
            result.add(new SandboxArtifactFile(unique, bytes, bytes.length));
        }
        return new ArtifactCollectionResult(List.copyOf(result), truncated);
    }

    private String resolveExecutable(String runtime, String entrypoint) {
        String effectiveRuntime =
                "auto".equals(runtime)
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
        String configured =
                properties.getSkill() != null ? properties.getSkill().getPythonExecutable() : null;
        return (configured != null && !configured.isBlank()) ? configured.trim() : "python3";
    }

    private static String sanitizeFlatFilename(String raw) {
        String base = Path.of(raw.replace('\\', '/')).getFileName().toString().trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base) || base.length() > 255) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        return base;
    }

    private static String dedupeFilename(
            String filename, java.util.Set<String> allocatedLower, Map<String, Integer> nextSuffix) {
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
