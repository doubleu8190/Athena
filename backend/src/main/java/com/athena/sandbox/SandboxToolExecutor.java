package com.athena.sandbox;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 通用沙盒脚本工具执行器（供内置 sandbox_execute 工具调用）。
 */
@Service
public class SandboxToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(SandboxToolExecutor.class);

    private final AthenaProperties properties;
    private final SandboxExecutionClient sandboxExecutionClient;
    private final SandboxWorkspaceService workspaceService;
    private final ObjectStorageService objectStorageService;

    @Autowired
    public SandboxToolExecutor(
            AthenaProperties properties,
            SandboxExecutionClient sandboxExecutionClient,
            SandboxWorkspaceService workspaceService,
            ObjectStorageService objectStorageService) {
        this.properties = properties;
        this.sandboxExecutionClient = sandboxExecutionClient;
        this.workspaceService = workspaceService;
        this.objectStorageService = objectStorageService;
    }

    /**
     * 判断当前是否允许对外开放即时沙盒脚本执行（仅在开启工具开关且具备强隔离远程运行时可用）。
     */
    public boolean isAvailable() {
        return properties.getSandbox() != null
                && properties.getSandbox().isToolEnabled()
                && sandboxExecutionClient != null
                && sandboxExecutionClient.isIsolatedRuntimeAvailable();
    }

    /**
     * 在隔离沙盒中执行模型编写的任意受控脚本，挂载会话输入文件并回收产出文件。
     */
    public ToolExecutionResult execute(
            RunEntity resolvedRun, ToolExecutionContext context, Map<String, Object> arguments) {
        if (!isAvailable()) {
            return ToolExecutionResult.error(
                    "sandbox_isolation_required", "即时脚本执行仅在远程隔离沙盒可用时启用。");
        }
        if (context == null || context.ownerId() == null || context.ownerId().isBlank()) {
            return ToolExecutionResult.error("tool_context_invalid", "执行上下文缺少有效用户标识。");
        }
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();

        String runtime;
        try {
            String rawRuntime =
                    safeArgs.get("runtime") instanceof String s ? s : "python";
            runtime = SandboxModels.normalizeRuntime(rawRuntime);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "不支持的沙盒运行环境，仅支持 python、bash、sh、node、auto。");
        }

        Object rawScript = safeArgs.get("script");
        if (!(rawScript instanceof String script) || script.isBlank() || script.indexOf('\0') >= 0) {
            return ToolExecutionResult.error("sandbox_script_invalid", "脚本内容不能为空且不得包含空字符。");
        }
        if (script.length() > SandboxModels.MAX_INLINE_SCRIPT_CHARS) {
            return ToolExecutionResult.error(
                    "sandbox_script_invalid",
                    "脚本长度超过上限（" + SandboxModels.MAX_INLINE_SCRIPT_CHARS + " 字符）。");
        }

        Integer explicitTimeoutSeconds =
                SandboxModels.extractExplicitTimeoutSeconds(safeArgs.get("timeout_seconds"));
        Duration timeout = resolveTimeout(explicitTimeoutSeconds);
        List<String> mergedInputIds =
                SandboxModels.mergeInputFileIds(
                        resolvedRun != null ? resolvedRun.getInputFileIds() : null,
                        safeArgs.get("input_file_ids"));

        if (context.approvedPayloadSha256() != null && !context.approvedPayloadSha256().isBlank()) {
            String actualHash =
                    SandboxModels.computeSandboxApprovalHash(
                            runtime, script, mergedInputIds, explicitTimeoutSeconds);
            if (!actualHash.equalsIgnoreCase(context.approvedPayloadSha256().trim())) {
                log.warn(
                        "sandbox_approval_hash_mismatch run_id={} tool_call_id={}",
                        context.runId(),
                        context.toolCallRecordId());
                return ToolExecutionResult.error(
                        "sandbox_approval_hash_mismatch",
                        "待执行脚本与已审批版本不一致，已拒绝执行。");
            }
        }

        List<SandboxInputFile> inputFiles;
        try {
            inputFiles =
                    workspaceService != null
                            ? workspaceService.loadInputFiles(
                                    context.sessionId(), context.ownerId(), mergedInputIds)
                            : List.of();
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "沙盒输入文件加载失败或无权访问。");
        }

        String executionId = Ids.newId("sbxexec");
        SandboxExecutionRequest request =
                new SandboxExecutionRequest(
                        executionId,
                        runtime,
                        null,
                        null,
                        script,
                        "{}",
                        timeout,
                        inputFiles);

        SandboxExecutionResult execResult;
        try {
            execResult = sandboxExecutionClient.execute(request);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), mapSandboxErrorMessage(e.getCode()));
        } catch (Exception e) {
            log.error("sandbox_execute_failed execution_id={}", executionId, e);
            return ToolExecutionResult.error("sandbox_execution_failed", "沙盒脚本执行失败。");
        }

        List<SavedArtifactInfo> savedArtifacts =
                workspaceService != null
                        ? workspaceService.persistArtifacts(
                                context.sessionId(),
                                context.ownerId(),
                                context.toolCallRecordId(),
                                execResult.artifacts())
                        : List.of();

        uploadExecutionLogQuietly(context.runId(), executionId, execResult.output());

        String outputText = buildOutputText(execResult.output(), savedArtifacts, execResult.artifactsTruncated());
        boolean truncated =
                execResult.truncated()
                        || (execResult.output() != null
                                && execResult.output().length() > SandboxModels.MAX_OUTPUT_CHARS);

        if (execResult.timedOut()) {
            String msg = outputText.isBlank() ? "沙盒脚本执行超时。" : outputText;
            return ToolExecutionResult.error("sandbox_execution_timeout", msg);
        }
        if (execResult.exitCode() != 0) {
            String msg =
                    outputText.isBlank()
                            ? "沙盒脚本退出码非零: " + execResult.exitCode()
                            : outputText;
            return ToolExecutionResult.error("sandbox_execution_failed", msg);
        }

        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("execution_id", executionId);
        outcome.put("runtime", runtime);
        outcome.put("exit_code", execResult.exitCode());
        outcome.put(
                "artifacts",
                savedArtifacts.stream().map(SavedArtifactInfo::toMap).toList());
        outcome.put(
                "summary",
                savedArtifacts.isEmpty()
                        ? "沙盒脚本执行成功"
                        : "沙盒脚本执行成功，已生成 " + savedArtifacts.size() + " 个产出文件");
        outcome.put("truncated", truncated);
        return ToolExecutionResult.ok(outputText, outcome);
    }

    private Duration resolveTimeout(Integer explicitTimeoutSeconds) {
        int defaultSec =
                properties.getSandbox() != null ? properties.getSandbox().getTimeoutSeconds() : 60;
        int maxSec =
                properties.getSandbox() != null
                        ? properties.getSandbox().getMaxTimeoutSeconds()
                        : 180;
        int target = defaultSec > 0 ? defaultSec : 60;
        if (explicitTimeoutSeconds != null) {
            target = Math.max(1, explicitTimeoutSeconds);
        }
        target = Math.min(target, Math.max(defaultSec, maxSec));
        return Duration.ofSeconds(target);
    }

    private void uploadExecutionLogQuietly(String runId, String executionId, String output) {
        if (objectStorageService == null
                || runId == null
                || runId.isBlank()
                || output == null
                || output.isEmpty()) {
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
