package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.JacksonConfig;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.tool.service.ToolApprovalFormatter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@link RunStreamService} SSE 流式订阅与共享 Redis 容器解绑验证。
 */
class RunStreamServiceTest {

    private RunMapper runMapper;
    private RunEventMapper runEventMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private RunToolCallMapper runToolCallMapper;
    private SubagentProjectionService projectionService;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        ToolCallProjectionHelper projectionHelper =
                new ToolCallProjectionHelper(
                        mock(ExecutionMessageMapper.class),
                        mock(McpToolMapper.class),
                        new ToolApprovalFormatter(),
                        JacksonConfig.sharedSnakeCaseMapper());
        projectionService =
                new SubagentProjectionService(
                        runMapper,
                        runToolCallMapper,
                        mock(RunInputRequestMapper.class),
                        conversationMessageMapper,
                        projectionHelper);
        when(conversationMessageMapper.listMainRunMessages(any(), any(), eq(200)))
                .thenReturn(List.of());
        when(runEventMapper.listAfterSequence(any(), any(), eq(0L), eq(500)))
                .thenReturn(List.of());
    }

    @Test
    void streamRunEventsReusesSharedRedisContainerAndRemovesListenerOnClose() throws Exception {
        RedisMessageListenerContainer sharedContainer = mock(RedisMessageListenerContainer.class);
        when(sharedContainer.isRunning()).thenReturn(true);

        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        conversationMessageMapper,
                        sharedContainer,
                        new ObjectMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService);

        RunEntity completed = new RunEntity();
        completed.setId("run_sse");
        completed.setSessionId("ses_1");
        completed.setOwnerId("usr_1");
        completed.setStatus(RunModels.STATUS_COMPLETED);
        completed.setExecutionEpoch(1L);
        completed.setEventSequence(0L);
        completed.setTriggerMessageId("msg_1");
        completed.setModelConfigVersionId("llmprof_1");
        completed.setQueuedAt(now);
        completed.setCreatedAt(now);

        when(runMapper.selectByIdSessionOwner("run_sse", "ses_1", "usr_1")).thenReturn(completed);

        SseEmitter emitter = sseService.streamRun("ses_1", "usr_1", "run_sse", 0L);
        assertNotNull(emitter);

        ChannelTopic expectedTopic = new ChannelTopic(RunEventPublisher.channelForRun("run_sse"));
        verify(sharedContainer, timeout(2000))
                .addMessageListener(any(MessageListener.class), eq(expectedTopic));
        verify(sharedContainer, timeout(2000))
                .removeMessageListener(any(MessageListener.class), eq(expectedTopic));
        verify(sharedContainer, never()).stop();
        verify(sharedContainer, never()).destroy();
    }

    @Test
    void waitingForSubagentsSnapshotProjectsTasksAndPushesOnEventSequenceAdvance()
            throws Exception {
        ObjectMapper snakeMapper = JacksonConfig.sharedSnakeCaseMapper();

        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        conversationMessageMapper,
                        (RedisMessageListenerContainer) null,
                        snakeMapper,
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService);

        RunEntity waitingParent = new RunEntity();
        waitingParent.setId("run_parent");
        waitingParent.setSessionId("ses_1");
        waitingParent.setOwnerId("usr_1");
        waitingParent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        waitingParent.setExecutionEpoch(1L);
        waitingParent.setEventSequence(1L);
        waitingParent.setDepth(0);

        RunEntity updatedParent = new RunEntity();
        updatedParent.setId("run_parent");
        updatedParent.setSessionId("ses_1");
        updatedParent.setOwnerId("usr_1");
        updatedParent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        updatedParent.setExecutionEpoch(1L);
        updatedParent.setEventSequence(2L);
        updatedParent.setDepth(0);

        RunEntity completedParent = new RunEntity();
        completedParent.setId("run_parent");
        completedParent.setSessionId("ses_1");
        completedParent.setOwnerId("usr_1");
        completedParent.setStatus(RunModels.STATUS_COMPLETED);
        completedParent.setExecutionEpoch(1L);
        completedParent.setEventSequence(3L);
        completedParent.setDepth(0);

        RunEntity child = new RunEntity();
        child.setId("sub_1");
        child.setSessionId("ses_1");
        child.setParentRunId("run_parent");
        child.setParentToolCallId("call_1");
        child.setSubagentSlug("researcher");
        child.setSubagentName("调研助手");
        child.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        child.setToolSnapshot(Map.of("task_index", 1, "task_summary", "查询行业数据"));
        child.setCreatedAt(now);

        RunToolCallEntity pendingCall = new RunToolCallEntity();
        pendingCall.setToolCallId("call_sub_mcp");
        pendingCall.setCallMessageId("emsg_1");
        pendingCall.setOrdinal(1L);
        pendingCall.setModelName("crm__search");
        pendingCall.setToolKind("mcp");
        pendingCall.setRequestedAt(now);

        when(runMapper.selectByIdSessionOwner("run_parent", "ses_1", "usr_1"))
                .thenReturn(waitingParent, waitingParent, updatedParent, completedParent);
        when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(child));
        when(runToolCallMapper.selectPendingApprovals("sub_1")).thenReturn(List.of(pendingCall));

        SseEmitter emitter = sseService.streamRun("ses_1", "usr_1", "run_parent", 0L);
        assertNotNull(emitter);

        // 等待异步虚拟线程完成 3 次投影：首帧 waiting_for_subagents + eventSequence=2 刷新 + 终态 completed
        verify(runMapper, timeout(3000).atLeast(3)).listByParentRunId("run_parent");
        verify(runMapper, timeout(3000).atLeast(4))
                .selectByIdSessionOwner("run_parent", "ses_1", "usr_1");

        // 直接序列化 snapshot payload 验证与前端 sseParsers.ts 的 snake_case 字段契约对齐
        String serialized =
                snakeMapper.writeValueAsString(
                        sseService.buildSnapshotPayload(waitingParent, "ses_1"));
        JsonNode root = snakeMapper.readTree(serialized);
        assertEquals("waiting_for_subagents", root.get("status").asText());
        assertEquals("sub_1", root.get("subagent_tasks").get(0).get("sub_run_id").asText());
        assertEquals("call_1", root.get("subagent_tasks").get(0).get("parent_tool_call_id").asText());
        assertEquals(
                "call_sub_mcp",
                root.get("pending_subagent_approvals").get(0).get("call_id").asText());
        assertTrue(root.get("pending_subagent_approvals").get(0).has("batch_message_id"));
        assertTrue(root.get("pending_subagent_approvals").get(0).has("requested_at"));
    }

    @Test
    void handlePubSubMessageForwardsTextAndReasoningDeltasWithoutAdvancingCursor()
            throws Exception {
        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        conversationMessageMapper,
                        (RedisMessageListenerContainer) null,
                        new ObjectMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService);

        List<String> frames = new java.util.ArrayList<>();
        SseEmitter emitter =
                new SseEmitter() {
                    @Override
                    public void send(SseEventBuilder builder) {
                        StringBuilder sb = new StringBuilder();
                        for (var part : builder.build()) {
                            sb.append(part.getData());
                        }
                        frames.add(sb.toString());
                    }
                };
        RunStreamService.SseSession session =
                new RunStreamService.SseSession(emitter, "run_1", 2L, 3L);
        session.status = RunModels.STATUS_RUNNING;

        sseService.handlePubSubMessage(
                session,
                "{\"ephemeral\":true,\"execution_epoch\":2,\"type\":\"text_delta\",\"payload\":{\"text\":\"你好\"}}");
        sseService.handlePubSubMessage(
                session,
                "{\"ephemeral\":true,\"execution_epoch\":2,\"type\":\"reasoning_delta\",\"payload\":{\"text\":\"思考中\",\"round_no\":2}}");
        sseService.handlePubSubMessage(
                session,
                "{\"ephemeral\":true,\"type\":\"unknown_ephemeral\",\"payload\":{\"text\":\"ignore\"}}");
        sseService.handlePubSubMessage(
                session,
                "{\"ephemeral\":false,\"id\":\"evt_4\",\"run_id\":\"run_1\",\"sequence\":4,\"type\":\"run_step\",\"payload\":{\"k\":1}}");

        assertEquals(3, frames.size());
        assertEquals(4L, session.cursor);
        assertEquals(3L, session.streamSequence);
        assertTrue(frames.get(0).contains("event:text_delta"));
        assertTrue(frames.get(0).contains("\"text\":\"你好\""));
        assertTrue(frames.get(1).contains("event:reasoning_delta"));
        assertTrue(frames.get(1).contains("\"round_no\":2"));
        assertTrue(frames.get(1).contains("\"text\":\"思考中\""));
        assertTrue(frames.get(2).contains("event:run_event"));
        assertTrue(frames.get(2).contains("\"sequence\":4"));
    }

    @Test
    void staleAndTerminalDeltasAreDroppedAndConfirmedNewEpochSnapshotPrecedesDelta()
            throws Exception {
        RunStreamService service =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        conversationMessageMapper,
                        (RedisMessageListenerContainer) null,
                        JacksonConfig.sharedSnakeCaseMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService);
        List<String> frames = new java.util.ArrayList<>();
        SseEmitter emitter =
                new SseEmitter() {
                    @Override
                    public void send(SseEventBuilder builder) {
                        StringBuilder frame = new StringBuilder();
                        for (var part : builder.build()) {
                            frame.append(part.getData());
                        }
                        frames.add(frame.toString());
                    }
                };
        RunStreamService.SseSession session =
                new RunStreamService.SseSession(
                        emitter, "run_epoch", "ses_1", "usr_1", 1L, 0L);
        session.status = RunModels.STATUS_RUNNING;
        service.handlePubSubMessage(
                session,
                "{\"ephemeral\":true,\"execution_epoch\":0,\"type\":\"text_delta\",\"payload\":{\"text\":\"stale\"}}");
        assertTrue(frames.isEmpty(), "旧 epoch 的正文必须丢弃");

        RunEntity current = new RunEntity();
        current.setId("run_epoch");
        current.setSessionId("ses_1");
        current.setOwnerId("usr_1");
        current.setStatus(RunModels.STATUS_RUNNING);
        current.setExecutionEpoch(2L);
        current.setEventSequence(5L);
        current.setDepth(0);
        when(runMapper.selectByIdSessionOwner("run_epoch", "ses_1", "usr_1"))
                .thenReturn(current);
        // A queued snapshot may still be cached when the next worker emits its first token.
        session.status = RunModels.STATUS_QUEUED;
        service.handlePubSubMessage(
                session,
                "{\"ephemeral\":true,\"execution_epoch\":2,\"type\":\"text_delta\",\"payload\":{\"text\":\"current\"}}");

        assertEquals(2, frames.size());
        assertEquals(5L, session.cursor);
        assertTrue(frames.get(0).contains("snapshot"));
        assertTrue(frames.get(0).contains("\"execution_epoch\":2"));
        assertTrue(frames.get(1).contains("text_delta"));
        assertTrue(frames.get(1).contains("current"));

        session.status = RunModels.STATUS_COMPLETED;
        service.handlePubSubMessage(
                session,
                "{\"ephemeral\":true,\"execution_epoch\":2,\"type\":\"text_delta\",\"payload\":{\"text\":\"after-terminal\"}}");
        assertEquals(2, frames.size(), "终态后的 delta 必须丢弃");
    }
}
