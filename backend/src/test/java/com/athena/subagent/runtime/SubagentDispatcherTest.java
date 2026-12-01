package com.athena.subagent.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.service.AccessPolicyService;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.subagent.runtime.SubagentDispatcher.SubagentToolCandidate;
import com.athena.subagent.runtime.SubagentDispatcher.SubagentToolRunner;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;

class SubagentDispatcherTest {

    private SubagentMapper subagentMapper;
    private AccessPolicyService accessPolicyService;
    private ModelProfileService modelProfileService;
    private OpenAiStreamingClient openAiClient;
    private SubagentDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        subagentMapper = mock(SubagentMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        modelProfileService = mock(ModelProfileService.class);
        openAiClient = mock(OpenAiStreamingClient.class);
        dispatcher =
                new SubagentDispatcher(
                        subagentMapper, accessPolicyService, modelProfileService, openAiClient);
    }

    @Test
    void filtersToolsByAllowedToolIdsAndBlocksUnauthorizedToolCalls() {
        RunEntity parentRun = new RunEntity();
        parentRun.setId("run_1");
        parentRun.setOwnerId("usr_1");
        parentRun.setDepth(0);
        parentRun.setModelConfigVersionId("prof_default");

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sub_1");
        sub.setSlug("analyst");
        sub.setName("数据分析助手");
        sub.setSystemPrompt("你是数据分析师");
        sub.setAllowedToolIds(List.of("builtin_knowledge_search"));
        sub.setVisibilityScope("company");
        sub.setEnabled(true);
        sub.setMaxLlmRequests(3);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.resolveRuntimeCredentials("prof_default"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "prof_default",
                                "GPT-4o",
                                "https://api.openai.com/v1",
                                "gpt-4o",
                                "sk-1",
                                128_000,
                                "o200k_base",
                                true,
                                true,
                                false,
                                4096,
                                60,
                                300,
                                4,
                                0.2,
                                false,
                                1));

        // 第一轮 LLM 试图调用未授权的工具 save_user_memory，第二轮返回最终答案
        StreamResult round1 =
                new StreamResult(
                        "",
                        null,
                        List.of(new MergedToolCall("tc_1", "save_user_memory", "{\"content\":\"x\"}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        StreamResult round2 =
                new StreamResult("分析完成", null, List.of(), "stop", new UsageInfo(20, 5, 25));
        when(openAiClient.stream(any(), any(), any())).thenReturn(round1, round2);

        List<SubagentToolCandidate> candidates =
                List.of(
                        new SubagentToolCandidate(
                                "builtin_knowledge_search",
                                "knowledge_search",
                                Map.of("type", "function", "function", Map.of("name", "knowledge_search"))),
                        new SubagentToolCandidate(
                                "builtin_save_user_memory",
                                "save_user_memory",
                                Map.of("type", "function", "function", Map.of("name", "save_user_memory"))));

        AtomicBoolean runnerCalled = new AtomicBoolean(false);
        SubagentToolRunner runner =
                (r, name, args) -> {
                    runnerCalled.set(true);
                    return ToolExecutionResult.ok("ok", Map.of());
                };

        ToolExecutionResult res =
                dispatcher.dispatch(parentRun, "analyst", "请分析", candidates, runner);
        assertTrue(res.success());
        assertEquals("分析完成", res.outputText());
        assertFalse(runnerCalled.get(), "未授权工具 save_user_memory 不得触发 toolRunner");

        // 验证传给 OpenAI 的 tools 仅包含 allowed_tool_ids 内的 knowledge_search
        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(openAiClient, org.mockito.Mockito.times(2))
                .stream(any(), reqCaptor.capture(), any());
        List<Map<String, Object>> sentTools = reqCaptor.getAllValues().get(0).tools();
        assertEquals(1, sentTools.size());
        assertEquals(
                "knowledge_search",
                ((Map<?, ?>) sentTools.get(0).get("function")).get("name"));

        // 验证第二轮回传给模型的工具结果为 subagent_tool_forbidden 拦截信息
        ChatCompletionRequest secondReq = reqCaptor.getAllValues().get(1);
        String toolResultMsg = secondReq.messages().get(secondReq.messages().size() - 1).content().toString();
        assertTrue(toolResultMsg.contains("无权调用未授权工具"));
        verify(subagentMapper, never()).insert(any(SubagentEntity.class));
    }

    @Test
    void multiRoundToolCallShouldSerializeAssistantToolCallsForSecondRound() {
        RunEntity parentRun = new RunEntity();
        parentRun.setId("run_2");
        parentRun.setOwnerId("usr_1");
        parentRun.setDepth(0);
        parentRun.setModelConfigVersionId("prof_default");

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sub_2");
        sub.setSlug("kb_researcher");
        sub.setName("知识库检索专家");
        sub.setSystemPrompt("请检索知识库后回答");
        sub.setAllowedToolIds(List.of("builtin_knowledge_search"));
        sub.setVisibilityScope("company");
        sub.setEnabled(true);
        sub.setMaxLlmRequests(4);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.resolveRuntimeCredentials("prof_default"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "prof_default",
                                "MiMo",
                                "https://api.example.com/v1",
                                "mimo-v2",
                                "sk-1",
                                128_000,
                                "o200k_base",
                                true,
                                true,
                                false,
                                4096,
                                60,
                                300,
                                4,
                                0.2,
                                false,
                                1));

        StreamResult round1 =
                new StreamResult(
                        "",
                        null,
                        List.of(new MergedToolCall("tc_kb_1", "knowledge_search", "{\"query\":\"架构\"}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        StreamResult round2 =
                new StreamResult("检索完成：结论如下", null, List.of(), "stop", new UsageInfo(20, 8, 28));
        when(openAiClient.stream(any(), any(), any())).thenReturn(round1, round2);

        List<SubagentToolCandidate> candidates =
                List.of(
                        new SubagentToolCandidate(
                                "builtin_knowledge_search",
                                "knowledge_search",
                                Map.of("type", "function", "function", Map.of("name", "knowledge_search"))));

        SubagentToolRunner runner =
                (r, name, args) -> ToolExecutionResult.ok("命中文档片段 A", Map.of("hits", 1));

        ToolExecutionResult res =
                dispatcher.dispatch(parentRun, "kb_researcher", "查一下架构规范", candidates, runner);

        assertTrue(res.success());
        assertEquals("检索完成：结论如下", res.outputText());

        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(openAiClient, org.mockito.Mockito.times(2))
                .stream(any(), reqCaptor.capture(), any());

        ChatCompletionRequest secondReq = reqCaptor.getAllValues().get(1);
        ChatMessage assistantMsg =
                secondReq.messages().stream()
                        .filter(m -> "assistant".equals(m.role()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(1, assistantMsg.toolCalls().size());
        Map<String, Object> tcMap = assistantMsg.toolCalls().get(0);
        assertEquals("tc_kb_1", tcMap.get("id"));
        assertEquals("function", tcMap.get("type"));
        assertEquals("knowledge_search", ((Map<?, ?>) tcMap.get("function")).get("name"));

        ChatMessage toolMsg = secondReq.messages().get(secondReq.messages().size() - 1);
        assertEquals("tool", toolMsg.role());
        assertEquals("tc_kb_1", toolMsg.toolCallId());
        assertEquals("命中文档片段 A", toolMsg.content());
    }

    @Test
    void propagatesLlmInterruptedWithoutSwallowingAsToolError() {
        RunEntity parentRun = new RunEntity();
        parentRun.setId("run_3");
        parentRun.setOwnerId("usr_1");
        parentRun.setDepth(0);
        parentRun.setModelConfigVersionId("prof_default");

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sub_3");
        sub.setSlug("analyst");
        sub.setName("数据分析助手");
        sub.setSystemPrompt("你是数据分析师");
        sub.setAllowedToolIds(List.of());
        sub.setVisibilityScope("company");
        sub.setEnabled(true);
        sub.setMaxLlmRequests(2);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.resolveRuntimeCredentials("prof_default"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "prof_default",
                                "GPT-4o",
                                "https://api.openai.com/v1",
                                "gpt-4o",
                                "sk-1",
                                128_000,
                                "o200k_base",
                                true,
                                true,
                                false,
                                4096,
                                60,
                                300,
                                4,
                                0.2,
                                false,
                                1));
        when(openAiClient.stream(any(), any(), any()))
                .thenThrow(new LlmClientException("llm_interrupted", "LLM stream interrupted"));

        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                dispatcher.dispatch(
                                        parentRun, "analyst", "请分析", List.of(), null));
        assertEquals("llm_interrupted", ex.getErrorCode());
    }
}
