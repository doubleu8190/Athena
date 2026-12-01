package com.athena.subagent.runtime;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;

/**
 * Subagent 委派调度器：在受限工具白名单与最大嵌套深度约束下执行子智能体轮次。
 */
@Service
public class SubagentDispatcher {

    private static final Logger log = LoggerFactory.getLogger(SubagentDispatcher.class);
    private static final int DEFAULT_MAX_LLM_REQUESTS = 8;
    private static final int DEFAULT_TIMEOUT_SECONDS = 120;

    /**
     * 子智能体工具执行回调，由 AthenaToolExecutionBridge 注入以复用统一工具路由。
     */
    @FunctionalInterface
    public interface SubagentToolRunner {
        ToolExecutionResult executeAllowedTool(
                RunEntity parentRun, String toolName, String argumentsJson);
    }

    private final SubagentMapper subagentMapper;
    private final AccessPolicyService accessPolicyService;
    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient openAiClient;

    public SubagentDispatcher(
            SubagentMapper subagentMapper,
            AccessPolicyService accessPolicyService,
            ModelProfileService modelProfileService,
            OpenAiStreamingClient openAiClient) {
        this.subagentMapper = subagentMapper;
        this.accessPolicyService = accessPolicyService;
        this.modelProfileService = modelProfileService;
        this.openAiClient = openAiClient;
    }

    /**
     * 可供 Subagent 白名单过滤的候选工具条目。
     */
    public record SubagentToolCandidate(
            String toolId, String modelName, Map<String, Object> schema) {}

    /**
     * 执行单次子智能体委派任务，限制最大嵌套深度以防止无限递归。
     */
    public ToolExecutionResult dispatch(
            RunEntity parentRun,
            String subagentSlug,
            String taskPrompt,
            List<SubagentToolCandidate> candidateTools,
            SubagentToolRunner toolRunner) {
        if (parentRun == null) {
            return ToolExecutionResult.error("subagent_context_invalid", "缺少有效 Run 上下文。");
        }
        int currentDepth = parentRun.getDepth() != null ? parentRun.getDepth() : 0;
        if (currentDepth >= SubagentModels.MAX_SUBAGENT_DEPTH) {
            return ToolExecutionResult.error(
                    "subagent_max_depth_exceeded", "已达到子智能体最大嵌套深度，禁止继续委派。");
        }
        if (subagentSlug == null || subagentSlug.isBlank() || taskPrompt == null || taskPrompt.isBlank()) {
            return ToolExecutionResult.error(
                    "subagent_dispatch_invalid", "缺少 subagent slug 或任务描述。");
        }

        SubagentEntity subagent =
                subagentMapper.selectOne(
                        new LambdaQueryWrapper<SubagentEntity>()
                                .eq(SubagentEntity::getSlug, subagentSlug.trim())
                                .eq(SubagentEntity::getEnabled, true)
                                .isNull(SubagentEntity::getDeletedAt));
        if (subagent == null) {
            return ToolExecutionResult.error("subagent_not_found", "未找到可用子智能体。");
        }

        ResourceAccessTarget target =
                new ResourceAccessTarget(
                        ResourceType.SUBAGENT,
                        subagent.getId(),
                        VisibilityScope.fromValue(subagent.getVisibilityScope()),
                        null,
                        subagent.getOwnerDepartmentId());
        if (!accessPolicyService.canReadTarget(parentRun.getOwnerId(), target)) {
            return ToolExecutionResult.error("subagent_not_found", "无权访问该子智能体。");
        }

        String profileId =
                subagent.getModelProfileId() != null && !subagent.getModelProfileId().isBlank()
                        ? subagent.getModelProfileId()
                        : parentRun.getModelConfigVersionId();
        RuntimeModelProfile runtimeProfile;
        try {
            runtimeProfile = modelProfileService.resolveRuntimeCredentials(profileId);
        } catch (DomainException e) {
            return ToolExecutionResult.error(e.getCode(), "子智能体模型配置不可用。");
        }

        int maxRounds =
                subagent.getMaxLlmRequests() != null
                        ? subagent.getMaxLlmRequests()
                        : DEFAULT_MAX_LLM_REQUESTS;
        int timeoutSeconds =
                subagent.getTimeoutSeconds() != null
                        ? subagent.getTimeoutSeconds()
                        : DEFAULT_TIMEOUT_SECONDS;

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", subagent.getSystemPrompt()));
        messages.add(ChatMessage.ofText("user", taskPrompt.trim()));

        // 按 subagent.allowedToolIds 精确过滤候选工具 Schema，且始终排除 dispatch_subagents
        java.util.Set<String> allowedIds =
                subagent.getAllowedToolIds() != null
                        ? java.util.Set.copyOf(subagent.getAllowedToolIds())
                        : java.util.Set.of();
        List<Map<String, Object>> safeTools = new ArrayList<>();
        java.util.Set<String> allowedModelNames = new java.util.LinkedHashSet<>();
        if (candidateTools != null && !allowedIds.isEmpty()) {
            for (SubagentToolCandidate candidate : candidateTools) {
                if (candidate == null || candidate.modelName() == null) {
                    continue;
                }
                if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(candidate.toolId())
                        || SubagentModels.FORBIDDEN_TOOL_IDS.contains(candidate.modelName())) {
                    continue;
                }
                if (allowedIds.contains(candidate.toolId())
                        || allowedIds.contains(candidate.modelName())) {
                    if (candidate.schema() != null) {
                        safeTools.add(candidate.schema());
                    }
                    allowedModelNames.add(candidate.modelName());
                }
            }
        }
        String finalAnswer = "";

        // 分离并约束子智能体单块空闲超时与总超时
        int readTimeout =
                Math.max(1, Math.min(timeoutSeconds, runtimeProfile.requestTimeoutSeconds()));
        int totalTimeout =
                Math.max(
                        1,
                        Math.min(
                                timeoutSeconds,
                                Math.max(
                                        runtimeProfile.requestTimeoutSeconds(),
                                        runtimeProfile.executionTimeoutSeconds())));
        for (int round = 0; round < maxRounds; round++) {
            ChatCompletionRequest req =
                    new ChatCompletionRequest(
                            List.copyOf(messages),
                            safeTools.isEmpty() ? null : safeTools,
                            safeTools.isEmpty() ? null : "auto",
                            null,
                            null,
                            readTimeout,
                            totalTimeout);
            StreamResult result;
            try {
                result = openAiClient.stream(runtimeProfile, req, new StreamListener() {});
            } catch (LlmClientException lce) {
                if ("llm_interrupted".equals(lce.getErrorCode())
                        || Thread.currentThread().isInterrupted()) {
                    // 失租或调度中断必须直接向上透传终止外层 Run，不可降级吞掉为子智能体工具错误
                    throw lce;
                }
                log.warn(
                        "subagent_llm_call_failed slug={} round={} err={}",
                        subagent.getSlug(),
                        round,
                        lce.getMessage());
                return ToolExecutionResult.error(
                        "subagent_execution_failed", "子智能体推理调用失败。");
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new LlmClientException(
                            "llm_interrupted", 0, "Subagent execution interrupted", e);
                }
                log.warn(
                        "subagent_llm_call_failed slug={} round={} err={}",
                        subagent.getSlug(),
                        round,
                        e.getMessage());
                return ToolExecutionResult.error(
                        "subagent_execution_failed", "子智能体推理调用失败。");
            }

            if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                finalAnswer = result.content() != null ? result.content() : "";
                break;
            }

            // 记录助手工具调用消息（与 RunExecutor / OpenAiStreamingClient 协议一致）并依次执行白名单内工具
            List<Map<String, Object>> serializedToolCalls = new ArrayList<>();
            for (MergedToolCall tc : result.toolCalls()) {
                serializedToolCalls.add(
                        Map.of(
                                "id",
                                tc.id(),
                                "type",
                                "function",
                                "function",
                                Map.of("name", tc.name(), "arguments", tc.arguments())));
            }
            messages.add(
                    new ChatMessage(
                            "assistant",
                            result.content() != null ? result.content() : "",
                            null,
                            serializedToolCalls));

            for (MergedToolCall tc : result.toolCalls()) {
                ToolExecutionResult toolOut;
                if (!allowedModelNames.contains(tc.name())
                        || SubagentModels.FORBIDDEN_TOOL_IDS.contains(tc.name())) {
                    // 二次白名单拦截：防止模型幻觉或越权调用未授权工具
                    toolOut =
                            ToolExecutionResult.error(
                                    "subagent_tool_forbidden",
                                    "子智能体无权调用未授权工具: " + tc.name());
                } else if (toolRunner != null) {
                    toolOut =
                            toolRunner.executeAllowedTool(
                                    parentRun, tc.name(), tc.arguments());
                } else {
                    toolOut =
                            ToolExecutionResult.error(
                                    "tool_unavailable", "子智能体无权执行该工具。");
                }
                messages.add(
                        ChatMessage.ofToolResult(
                                tc.id(),
                                toolOut.outputText() != null ? toolOut.outputText() : ""));
            }
            finalAnswer = result.content() != null ? result.content() : "";
        }

        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("subagent_slug", subagent.getSlug());
        outcome.put("subagent_name", subagent.getName());
        outcome.put("summary", finalAnswer.length() > 300 ? finalAnswer.substring(0, 300) : finalAnswer);
        outcome.put("truncated", false);
        return ToolExecutionResult.ok(finalAnswer, outcome);
    }

    /**
     * 校验嵌套深度是否允许继续委派。
     */
    public void validateNestingDepth(int depth) {
        if (depth >= SubagentModels.MAX_SUBAGENT_DEPTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_max_depth_exceeded");
        }
    }
}
