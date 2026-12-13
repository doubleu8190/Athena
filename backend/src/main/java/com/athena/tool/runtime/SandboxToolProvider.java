package com.athena.tool.runtime;

import com.athena.config.AthenaProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.sandbox.SandboxModels;
import com.athena.sandbox.SandboxModels.SandboxToolInvocation;
import com.athena.sandbox.SandboxModels.SandboxToolOutcome;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 隔离沙盒脚本工具提供者（sandbox_execute）。
 */
@Component
public class SandboxToolProvider implements ToolProvider {

        private static final Map<String, Object> SCHEMA_SANDBOX_EXECUTE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "runtime",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("python", "bash", "sh", "node", "auto"),
                                                        "description",
                                                        "脚本运行环境：python（预装 numpy/pandas/scipy/matplotlib/seaborn/openpyxl/pypdf/python-docx/pillow 等）、bash、sh、node 或 auto"),
                                        "script",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "minLength",
                                                        1,
                                                        "maxLength",
                                                        SandboxModels.MAX_INLINE_SCRIPT_CHARS,
                                                        "description",
                                                        "要执行的完整脚本代码。输入文件位于 /workspace/inputs/，生成供用户下载的文件请写入 /workspace/outputs/"),
                                        "purpose",
                                        Map.of(
                                                        "type",
                                                        "string",
                                                        "maxLength",
                                                        200,
                                                        "description",
                                                        "简述本次脚本执行目的，用于人工审批卡片展示"),
                                        "input_file_ids",
                                        Map.of(
                                                        "type",
                                                        "array",
                                                        "items",
                                                        Map.of("type", "string", "minLength", 1),
                                                        "maxItems",
                                                        20,
                                                        "description",
                                                        "需要挂载到 /workspace/inputs/ 的会话文件 ID 列表"),
                                        "timeout_seconds",
                                        Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        180,
                                                        "description",
                                                        "执行超时秒数（可选，默认 60 秒）")),
                        "required",
                        List.of("runtime", "script"),
                        "additionalProperties",
                        false);

        private final SandboxToolExecutor sandboxToolExecutor;
        private final SandboxProperties sandboxProperties;
        private final ToolArgumentsValidator argumentsValidator;

        @Autowired
        public SandboxToolProvider(
                        SandboxToolExecutor sandboxToolExecutor,
                        SandboxProperties sandboxProperties,
                        ToolArgumentsValidator argumentsValidator) {
                this.sandboxToolExecutor = sandboxToolExecutor;
                this.sandboxProperties = sandboxProperties != null ? sandboxProperties : new SandboxProperties();
                this.argumentsValidator = argumentsValidator;
        }

        public SandboxToolProvider(
                        SandboxToolExecutor sandboxToolExecutor,
                        AthenaProperties athenaProperties,
                        ToolArgumentsValidator argumentsValidator) {
                this(
                                sandboxToolExecutor,
                                athenaProperties != null ? athenaProperties.getSandbox() : new SandboxProperties(),
                                argumentsValidator);
        }

        @Override
        public int order() {
                return 20;
        }

        @Override
        public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
                if (!isSandboxToolEnabled()) {
                        return List.of();
                }
                return List.of(
                                new ToolDescriptor(
                                                SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                                                SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                                                ToolProvider.buildFunctionTool(
                                                                SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                                                                "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本（完全断网，预装 pandas/openpyxl/matplotlib/pypdf 等常用库；会话输入文件位于 /workspace/inputs/，写入 /workspace/outputs/ 的产物会自动保存为可下载的会话文件）",
                                                                SCHEMA_SANDBOX_EXECUTE)));
        }

        @Override
        public boolean supports(String toolName) {
                if (toolName == null) {
                        return false;
                }
                String trimmed = toolName.trim();
                return SandboxModels.SANDBOX_EXECUTE_TOOL_ID.equals(trimmed)
                                || SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME.equals(trimmed);
        }

        @Override
        public PreparedToolCall prepare(
                        ToolRunView run,
                        ToolExecutionContext context,
                        boolean isSubagentRun,
                        Set<String> subagentAllowedToolIds) {
                String name = context.toolName().trim();
                boolean requiresApproval = isSandboxRequiresApproval();
                if (isSubagentRun
                                && !ToolProvider.isToolAllowedForSubagent(
                                                subagentAllowedToolIds, SandboxModels.SANDBOX_EXECUTE_TOOL_ID, name)) {
                        return PreparedToolCall.failed(
                                        SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                                        "builtin",
                                        requiresApproval,
                                        ToolExecutionResult.error("subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
                }
                ValidationResult validation = argumentsValidator.parseAndValidate(context.argumentsJson(),
                                SCHEMA_SANDBOX_EXECUTE);
                if (!validation.valid()) {
                        return PreparedToolCall.failed(
                                        SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                                        "builtin",
                                        requiresApproval,
                                        ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
                }
                if (!isSandboxToolEnabled()) {
                        return PreparedToolCall.failed(
                                        SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                                        "builtin",
                                        requiresApproval,
                                        ToolExecutionResult.error(
                                                        "sandbox_isolation_required", "即时脚本执行仅在远程隔离沙盒可用时启用。"));
                }
                Map<String, Object> args = validation.arguments();
                Object rawScript = args.get("script");
                if (!(rawScript instanceof String script) || script.isBlank() || script.indexOf('\0') >= 0) {
                        return PreparedToolCall.failed(
                                        SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                                        "builtin",
                                        requiresApproval,
                                        ToolExecutionResult.error("sandbox_script_invalid", "脚本内容无效或包含非法空字符。"));
                }
                return PreparedToolCall.ready(
                                name,
                                SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                                "builtin",
                                requiresApproval,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                args,
                                null,
                                (execCtx, remainingTimeout) -> executeSandbox(run, execCtx, args));
        }

        private ToolExecutionResult executeSandbox(
                        ToolRunView resolvedRun, ToolExecutionContext context, Map<String, Object> args) {
                if (!isSandboxToolEnabled()) {
                        return ToolExecutionResult.error(
                                        "sandbox_isolation_required", "即时脚本执行仅在远程隔离沙盒可用时启用。");
                }
                SandboxToolInvocation invocation = new SandboxToolInvocation(
                                context != null ? context.runId() : null,
                                context != null ? context.sessionId() : null,
                                context != null ? context.ownerId() : null,
                                context != null ? context.toolCallRecordId() : null,
                                resolvedRun != null ? resolvedRun.inputFileIds() : null,
                                args);
                SandboxToolOutcome outcome = sandboxToolExecutor.execute(invocation);
                if (!outcome.success()) {
                        return ToolExecutionResult.error(
                                        outcome.errorCode(),
                                        outcome.outputText() != null ? outcome.outputText() : "沙盒执行失败。");
                }
                return ToolExecutionResult.ok(outcome.outputText(), outcome.outcome());
        }

        private boolean isSandboxToolEnabled() {
                return sandboxToolExecutor.isAvailable() && sandboxProperties.isToolEnabled();
        }

        private boolean isSandboxRequiresApproval() {
                return sandboxProperties.isToolRequiresApproval();
        }
}
