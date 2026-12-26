package com.athena.sandbox;

import com.athena.common.ArchivePaths;
import com.athena.common.BuiltinToolIds;
import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.SandboxProperties;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 沙盒执行领域常量、路径/运行时规范化辅助函数及请求响应 DTO。
 */
public final class SandboxModels {

    private static final TypeReference<LinkedHashMap<String, Object>> LINKED_MAP_TYPE =
            new TypeReference<>() {};

    private SandboxModels() {
    }

    public static final String SANDBOX_EXECUTE_TOOL_ID = BuiltinToolIds.SANDBOX_EXECUTE_TOOL_ID;
    public static final String SANDBOX_EXECUTE_FUNCTION_NAME = "sandbox_execute";

    public static final Set<String> ALLOWED_RUNTIMES = Set.of("python", "bash", "sh", "node", "auto");

    public static final Set<String> ALLOWED_SCRIPT_EXTENSIONS = Set.of(".py", ".sh", ".bash", ".js", ".mjs", ".cjs");

    public static final int MAX_INLINE_SCRIPT_CHARS = 64_000;
    public static final int MAX_LOG_BYTES = 512 * 1024;
    public static final int MAX_OUTPUT_CHARS = 32_000;

    /**
     * 判断技能包内脚本路径是否合法且为受支持脚本后缀。
     */
    public static boolean isSupportedScriptPath(String path) {
        if (CommonUtils.isBlank(path)) {
            return false;
        }
        try {
            String normalized = ArchivePaths.validateMemberPath(path, false);
            if (!normalized.startsWith("scripts/")) {
                return false;
            }
            String lower = normalized.toLowerCase(Locale.ROOT);
            for (String ext : ALLOWED_SCRIPT_EXTENSIONS) {
                if (lower.endsWith(ext)) {
                    return true;
                }
            }
            return false;
        } catch (DomainException ignored) {
            return false;
        }
    }

    /**
     * 根据脚本路径后缀推断沙盒运行时标识。
     */
    public static String inferRuntimeFromPath(String path) {
        if (path == null) {
            return "auto";
        }
        String lower = path.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".py")) {
            return "python";
        }
        if (lower.endsWith(".sh") || lower.endsWith(".bash")) {
            return "bash";
        }
        if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            return "node";
        }
        return "auto";
    }

    /**
     * 校验并规范化运行时标识。
     */
    public static String normalizeRuntime(String raw) {
        String trimmed = CommonUtils.trimToNull(raw);
        if (trimmed == null) {
            return "auto";
        }
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        if (!ALLOWED_RUNTIMES.contains(normalized)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_runtime_unsupported");
        }
        return normalized;
    }

    /**
     * 判断是否为内置沙盒即时脚本执行工具调用。
     */
    public static boolean isSandboxExecuteCall(String toolId, String functionName) {
        return SANDBOX_EXECUTE_TOOL_ID.equals(toolId)
                || SANDBOX_EXECUTE_FUNCTION_NAME.equals(functionName)
                || SANDBOX_EXECUTE_TOOL_ID.equals(functionName);
    }

    /**
     * 合并工具参数显式声明的输入文件 ID 与 Run 级附带的输入文件 ID（去重保序）。
     */
    public static List<String> mergeInputFileIds(
            List<String> runInputFileIds, Object rawExplicitIds) {
        Set<String> merged = new LinkedHashSet<>();
        if (rawExplicitIds instanceof List<?> explicitList) {
            for (Object item : explicitList) {
                if (item instanceof String s && !s.isBlank()) {
                    merged.add(s.trim());
                }
            }
        }
        if (runInputFileIds != null) {
            for (String id : runInputFileIds) {
                if (!CommonUtils.isBlank(id)) {
                    merged.add(id.trim());
                }
            }
        }
        return List.copyOf(merged);
    }

    /**
     * 解析参数中显式指定的超时秒数（未提供或非数字时返回 null）。
     */
    public static Integer extractExplicitTimeoutSeconds(Object rawTimeout) {
        if (rawTimeout instanceof Number num) {
            return Math.max(1, num.intValue());
        }
        return null;
    }

    static boolean isPositiveDuration(Duration duration) {
        return duration != null && !duration.isZero() && !duration.isNegative();
    }

    static int resolveTimeoutSeconds(Integer explicitTimeoutSeconds, SandboxProperties cfg) {
        int defaultSec = Math.max(1, cfg.timeoutSeconds());
        int maxSec = Math.max(defaultSec, cfg.maxTimeoutSeconds());
        int target = explicitTimeoutSeconds != null ? Math.max(1, explicitTimeoutSeconds) : defaultSec;
        return Math.min(target, maxSec);
    }

    static int resolveTimeoutSeconds(Duration requested, SandboxProperties cfg) {
        Integer explicit = isPositiveDuration(requested) ? (int) Math.max(1L, requested.toSeconds()) : null;
        return resolveTimeoutSeconds(explicit, cfg);
    }

    static String sanitizeFlatFilename(String raw, boolean fallbackToDefault) {
        if (CommonUtils.isBlank(raw)) {
            if (fallbackToDefault) {
                return "input_file";
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        String base = Path.of(raw.replace('\\', '/')).getFileName().toString().trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            if (fallbackToDefault) {
                return "input_file";
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        if (base.length() > 255) {
            if (fallbackToDefault) {
                return base.substring(0, 255);
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        return base;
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

    private static Map<String, Object> toSnakeCaseMap(Object value) {
        return JacksonConfig.sharedJsonMapper().convertValue(value, LINKED_MAP_TYPE);
    }

    /**
     * 计算待审批沙盒脚本执行载荷的规范 SHA-256 摘要（长度前缀单射编码，确保审批与待执行代码及参数强绑定）。
     */
    public static String computeSandboxApprovalHash(
            String normalizedRuntime,
            String script,
            List<String> mergedInputFileIds,
            Integer explicitTimeoutSeconds) {
        String rt = normalizedRuntime != null ? normalizedRuntime : "python";
        String sc = script != null ? script : "";
        String timeoutPart = explicitTimeoutSeconds != null ? explicitTimeoutSeconds.toString() : "";
        List<String> files = mergedInputFileIds != null ? mergedInputFileIds : List.of();
        StringBuilder sb = new StringBuilder(sc.length() + 128);
        sb.append("sandbox_approval_v1\n");
        sb.append(rt.length()).append(':').append(rt).append('\n');
        sb.append(timeoutPart.length()).append(':').append(timeoutPart).append('\n');
        sb.append(files.size()).append('\n');
        for (String f : files) {
            String safe = f != null ? f : "";
            sb.append(safe.length()).append(':').append(safe).append('\n');
        }
        sb.append(sc.length()).append(':').append(sc);
        return Hashes.sha256Hex(sb.toString());
    }

    /**
     * 统计脚本行数（空串为 0，其余按换行符计数）。
     */
    public static int countScriptLines(String script) {
        if (script == null || script.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < script.length(); i++) {
            if (script.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }

    /**
     * 面向审批卡片与步骤详情的沙盒脚本安全审阅投影（完整保留换行与缩进，绝不截断）。
     */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record SafeSandboxApprovalProjection(
            boolean canApprove,
            String runtime,
            String purpose,
            String script,
            String scriptSha256,
            int lineCount,
            int charCount,
            List<String> inputFileIds,
            Integer timeoutSeconds) {

        public SafeSandboxApprovalProjection {
            inputFileIds = inputFileIds != null ? List.copyOf(inputFileIds) : List.of();
        }

        public Map<String, Object> toMap() {
            return Collections.unmodifiableMap(toSnakeCaseMap(this));
        }
    }

    /**
     * 为内联脚本确定工作区相对入口路径。
     */
    public static String inlineScriptFilename(String runtime) {
        return switch (normalizeRuntime(runtime)) {
            case "python" -> "_inline/script.py";
            case "node" -> "_inline/script.js";
            default -> "_inline/script.sh";
        };
    }

    public record SandboxInputFile(String filename, byte[] content) {
    }

    public record SandboxArtifactFile(String filename, byte[] content, long sizeBytes) {
    }

    public record SandboxExecutionRequest(
            String executionId,
            String runtime,
            String entrypoint,
            byte[] packageZipBytes,
            String inlineScript,
            String parametersJson,
            Duration timeout,
            List<SandboxInputFile> inputFiles,
            String idempotencyKey,
            Integer memoryLimitMb) {

        public SandboxExecutionRequest(
                String executionId,
                String runtime,
                String entrypoint,
                byte[] packageZipBytes,
                String inlineScript,
                String parametersJson,
                Duration timeout,
                List<SandboxInputFile> inputFiles,
                String idempotencyKey) {
            this(
                    executionId,
                    runtime,
                    entrypoint,
                    packageZipBytes,
                    inlineScript,
                    parametersJson,
                    timeout,
                    inputFiles,
                    idempotencyKey,
                    null);
        }

        public SandboxExecutionRequest(
                String executionId,
                String runtime,
                String entrypoint,
                byte[] packageZipBytes,
                String inlineScript,
                String parametersJson,
                Duration timeout,
                List<SandboxInputFile> inputFiles) {
            this(
                    executionId,
                    runtime,
                    entrypoint,
                    packageZipBytes,
                    inlineScript,
                    parametersJson,
                    timeout,
                    inputFiles,
                    null,
                    null);
        }
    }

    public record SandboxExecutionResult(
            int exitCode,
            boolean timedOut,
            String output,
            boolean truncated,
            List<SandboxArtifactFile> artifacts,
            boolean artifactsTruncated,
            List<String> warnings) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record SavedArtifactInfo(
            String fileId, String filename, String mimeType, long sizeBytes, int outputIndex) {

        public Map<String, Object> toMap() {
            return toSnakeCaseMap(this);
        }
    }

    /**
     * 通用沙盒脚本工具调用入参（与 run 模块解耦）。
     */
    public record SandboxToolInvocation(
            String runId,
            String sessionId,
            String ownerId,
            String toolCallRecordId,
            List<String> runInputFileIds,
            Map<String, Object> arguments,
            com.athena.common.execution.ExecutionControl control,
            String idempotencyKey) {

        public SandboxToolInvocation {
            control = control != null ? control : com.athena.common.execution.ExecutionControl.NONE;
        }

        public SandboxToolInvocation(
                String runId,
                String sessionId,
                String ownerId,
                String toolCallRecordId,
                List<String> runInputFileIds,
                Map<String, Object> arguments,
                com.athena.common.execution.ExecutionControl control) {
            this(
                    runId,
                    sessionId,
                    ownerId,
                    toolCallRecordId,
                    runInputFileIds,
                    arguments,
                    control,
                    null);
        }

        public SandboxToolInvocation(
                String runId,
                String sessionId,
                String ownerId,
                String toolCallRecordId,
                List<String> runInputFileIds,
                Map<String, Object> arguments) {
            this(
                    runId,
                    sessionId,
                    ownerId,
                    toolCallRecordId,
                    runInputFileIds,
                    arguments,
                    com.athena.common.execution.ExecutionControl.NONE,
                    null);
        }
    }

    /**
     * 通用沙盒脚本工具执行结果（与 run 模块解耦）。
     */
    public record SandboxToolOutcome(
            boolean success,
            String outputText,
            String errorCode,
            Map<String, Object> outcome) {

        public static SandboxToolOutcome ok(String outputText, Map<String, Object> outcome) {
            return new SandboxToolOutcome(true, outputText, null, outcome);
        }

        public static SandboxToolOutcome error(String errorCode, String message) {
            Map<String, Object> errOutcome = new LinkedHashMap<>();
            errOutcome.put("status", "error");
            errOutcome.put("error_code", errorCode);
            errOutcome.put("summary", message);
            return new SandboxToolOutcome(false, message, errorCode, errOutcome);
        }
    }
}
