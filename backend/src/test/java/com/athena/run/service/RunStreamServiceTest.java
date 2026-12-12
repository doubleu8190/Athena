package com.athena.run.service;

import com.athena.run.enums.RunEventType;
import com.athena.run.enums.ToolKind;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.RedisStreamConfig.BlockingRedisConnectionProvider;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.tool.service.ToolApprovalFormatter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@link RunStreamService} SSE 流式订阅、XREAD 批次处理与快照契约验证。
 */
class RunStreamServiceTest {

    private RunMapper runMapper;
    private RunEventMapper runEventMapper;
    private RunReasoningMapper runReasoningMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private RunToolCallMapper runToolCallMapper;
    private SubagentProjectionService projectionService;
    private RunEventPublisher eventPublisher;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        runReasoningMapper = mock(RunReasoningMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        eventPublisher = mock(RunEventPublisher.class);
        ToolCallProjectionHelper projectionHelper =
                new ToolCallProjectionHelper(
                        mock(ExecutionMessageMapper.class),
                        mock(McpToolMapper.class),
                        new ToolApprovalFormatter(),
                        JacksonConfig.sharedSnakeCaseMapper(),
                        mock(com.athena.tool.runtime.McpIdentityArgumentBinder.class));
        projectionService =
                new SubagentProjectionService(
                        runMapper,
                        runToolCallMapper,
                        mock(RunInputRequestMapper.class),
                        conversationMessageMapper,
                        projectionHelper,
                        mock(RunSnapshotService.class));
        when(conversationMessageMapper.listMainRunMessages(any(), any(), eq(201)))
                .thenReturn(List.of());
        when(runEventMapper.listAfterSequence(any(), any(), eq(0L), eq(501)))
                .thenReturn(List.of());
        when(runReasoningMapper.listRoundNumbers(any())).thenReturn(List.of());
    }

    private AthenaProperties fastReconcileProps() {
        AthenaProperties props = new AthenaProperties();
        props.getRunStream().setReconcileIntervalMs(60L);
        props.getRunStream().setHeartbeatIntervalMs(10_000L);
        return props;
    }

    @Test
    void terminalRunAppliesRetentionAndCompletesImmediately() {
        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        JacksonConfig.sharedSnakeCaseMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService,
                        fastReconcileProps(),
                        mock(RunSnapshotService.class));

        RunEntity completed = new RunEntity();
        completed.setId("run_sse");
        completed.setSessionId("ses_1");
        completed.setOwnerId("usr_1");
        completed.setStatus(RunModels.STATUS_COMPLETED);
        completed.setExecutionEpoch(1L);
        completed.setEventSequence(0L);

        when(runMapper.selectByIdSessionOwner("run_sse", "ses_1", "usr_1")).thenReturn(completed);

        SseEmitter emitter = sseService.streamRun("ses_1", "usr_1", "run_sse", null);
        assertNotNull(emitter);
        verify(eventPublisher, timeout(2000)).applyTerminalRetention("run_sse");
    }

    @Test
    void waitingForSubagentsSnapshotProjectsTasksAndPushesOnEventSequenceAdvance()
            throws Exception {
        ObjectMapper snakeMapper = JacksonConfig.sharedSnakeCaseMapper();

        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        snakeMapper,
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService,
                        fastReconcileProps(),
                        mock(RunSnapshotService.class));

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
        child.setParentProtocolToolCallId("call_1");
        child.setSubagentSlug("researcher");
        child.setSubagentName("调研助手");
        child.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        child.setToolSnapshot(new RunToolSnapshot(null, 1, "查询行业数据"));
        child.setCreatedAt(now);

        RunToolCallEntity pendingCall = new RunToolCallEntity();
        pendingCall.setProtocolToolCallId("call_sub_mcp");
        pendingCall.setCallMessageId("emsg_1");
        pendingCall.setOrdinal(1L);
        pendingCall.setFunctionName("crm__search");
        pendingCall.setToolKind(ToolKind.MCP);
        pendingCall.setApprovalRequestedAt(now);

        when(runMapper.selectByIdSessionOwner("run_parent", "ses_1", "usr_1"))
                .thenReturn(waitingParent, waitingParent, updatedParent, completedParent);
        when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(child));
        when(runToolCallMapper.selectPendingApprovals("sub_1")).thenReturn(List.of(pendingCall));

        SseEmitter emitter = sseService.streamRun("ses_1", "usr_1", "run_parent", null);
        assertNotNull(emitter);

        verify(runMapper, timeout(3000).atLeast(3)).listByParentRunId("run_parent");
        verify(runMapper, timeout(3000).atLeast(4))
                .selectByIdSessionOwner("run_parent", "ses_1", "usr_1");

        String serialized =
                snakeMapper.writeValueAsString(
                        sseService.buildSnapshotPayload(
                                waitingParent,
                                "ses_1",
                                "reset",
                                true,
                                null,
                                List.of(1),
                                "strminst_1"));
        JsonNode root = snakeMapper.readTree(serialized);
        assertEquals("waiting_for_subagents", root.get("status").asText());
        assertEquals("reset", root.get("snapshot_mode").asText());
        assertTrue(root.get("cache_complete").asBoolean());
        assertEquals(1, root.get("saved_reasoning_rounds").get(0).asInt());
        assertEquals("sub_1", root.get("subagent_tasks").get(0).get("sub_run_id").asText());
        assertEquals("call_1", root.get("subagent_tasks").get(0).get("parent_protocol_tool_call_id").asText());
        assertEquals(
                "call_sub_mcp",
                root.get("pending_subagent_approvals").get(0).get("call_id").asText());
    }

    @Test
    void xReadBatchEmitsDeltasWithVersionedCursorsAndReplaysPersistedEventsInDbOrder()
            throws Exception {
        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        JacksonConfig.sharedSnakeCaseMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService,
                        fastReconcileProps(),
                        mock(RunSnapshotService.class));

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
                new RunStreamService.SseSession(emitter, "run_1", "ses_1", "usr_1", 2L, 3L);
        session.status = RunModels.STATUS_RUNNING;
        session.streamInstanceId = "strminst_1";

        RunEventEntity ev4 = new RunEventEntity();
        ev4.setId("evt_4");
        ev4.setRunId("run_1");
        ev4.setSessionId("ses_1");
        ev4.setSequence(4L);
        ev4.setType(RunEventType.RUN_STARTED);
        ev4.setPayload(Map.of("k", 1));
        ev4.setCreatedAt(now);
        when(runEventMapper.listAfterSequence("run_1", "ses_1", 3L, 100)).thenReturn(List.of(ev4));

        byte[] keyBytes = RunStreamProtocol.streamKey("run_1").getBytes(StandardCharsets.UTF_8);
        ByteRecord textRec =
                StreamRecords.rawBytes(
                                Map.of(
                                        "kind".getBytes(StandardCharsets.UTF_8),
                                        "text_delta".getBytes(StandardCharsets.UTF_8),
                                        "execution_epoch".getBytes(StandardCharsets.UTF_8),
                                        "2".getBytes(StandardCharsets.UTF_8),
                                        "round_no".getBytes(StandardCharsets.UTF_8),
                                        "1".getBytes(StandardCharsets.UTF_8),
                                        "delta_sequence".getBytes(StandardCharsets.UTF_8),
                                        "1".getBytes(StandardCharsets.UTF_8),
                                        "text".getBytes(StandardCharsets.UTF_8),
                                        "你好".getBytes(StandardCharsets.UTF_8)))
                        .withStreamKey(keyBytes)
                        .withId(RecordId.of("100-0"));
        ByteRecord staleRec =
                StreamRecords.rawBytes(
                                Map.of(
                                        "kind".getBytes(StandardCharsets.UTF_8),
                                        "text_delta".getBytes(StandardCharsets.UTF_8),
                                        "execution_epoch".getBytes(StandardCharsets.UTF_8),
                                        "1".getBytes(StandardCharsets.UTF_8),
                                        "round_no".getBytes(StandardCharsets.UTF_8),
                                        "1".getBytes(StandardCharsets.UTF_8),
                                        "delta_sequence".getBytes(StandardCharsets.UTF_8),
                                        "1".getBytes(StandardCharsets.UTF_8),
                                        "text".getBytes(StandardCharsets.UTF_8),
                                        "旧代次".getBytes(StandardCharsets.UTF_8)))
                        .withStreamKey(keyBytes)
                        .withId(RecordId.of("101-0"));
        ByteRecord eventRec =
                StreamRecords.rawBytes(
                                Map.of(
                                        "kind".getBytes(StandardCharsets.UTF_8),
                                        "run_event".getBytes(StandardCharsets.UTF_8),
                                        "sequence".getBytes(StandardCharsets.UTF_8),
                                        "4".getBytes(StandardCharsets.UTF_8)))
                        .withStreamKey(keyBytes)
                        .withId(RecordId.of("102-0"));

        boolean needRebootstrap =
                sseService.processXReadBatch(session, List.of(textRec, staleRec, eventRec));
        assertFalse(needRebootstrap);
        assertEquals(2, frames.size());
        assertEquals(4L, session.cursor);
        assertEquals("102-0", session.lastRedisId);
        assertTrue(frames.get(0).contains("v1:strminst_1:100-0"));
        assertTrue(frames.get(0).contains("\"delta_sequence\":1"));
        assertTrue(frames.get(1).contains("event:run_event"));
        assertTrue(frames.get(1).contains("\"sequence\":4"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void tryResumeFromCursorSendsReconcileSnapshotWithMissedEventsAndSavedRounds()
            throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        when(hashOps.entries(RunStreamProtocol.metaKey("run_1")))
                .thenReturn(
                        Map.of(
                                RunStreamProtocol.FIELD_STREAM_INSTANCE_ID, "strminst_1",
                                RunStreamProtocol.FIELD_EXECUTION_EPOCH, "1",
                                RunStreamProtocol.FIELD_EPOCH_START_ID, "1-0",
                                RunStreamProtocol.FIELD_COMPLETENESS, "complete"));
        when(streamOps.reverseRange(any(String.class), any(Range.class), any(Limit.class)))
                .thenReturn(
                        List.of(
                                StreamRecords.newRecord()
                                        .in(RunStreamProtocol.streamKey("run_1"))
                                        .withId(RecordId.of("9-0"))
                                        .ofMap(Map.of("kind", "run_event"))));

        RunEntity latest = new RunEntity();
        latest.setId("run_1");
        latest.setSessionId("ses_1");
        latest.setOwnerId("usr_1");
        latest.setStatus(RunModels.STATUS_RUNNING);
        latest.setExecutionEpoch(1L);
        latest.setEventSequence(10L);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenReturn(latest);

        RunEventEntity ev9 = new RunEventEntity();
        ev9.setId("evt_9");
        ev9.setRunId("run_1");
        ev9.setSessionId("ses_1");
        ev9.setSequence(9L);
        ev9.setType(RunEventType.TOOL_CALL_FINISHED);
        ev9.setPayload(Map.of("tool", "search"));
        ev9.setCreatedAt(now);

        RunEventEntity ev10 = new RunEventEntity();
        ev10.setId("evt_10");
        ev10.setRunId("run_1");
        ev10.setSessionId("ses_1");
        ev10.setSequence(10L);
        ev10.setType(RunEventType.RUN_REASONING_ROUND_SAVED);
        ev10.setPayload(Map.of("round_no", 1));
        ev10.setCreatedAt(now);

        when(runEventMapper.listAfterSequence("run_1", "ses_1", 0L, 501))
                .thenReturn(List.of(ev9, ev10));
        when(runReasoningMapper.listRoundNumbers("run_1")).thenReturn(List.of(1));

        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        redisTemplate,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        JacksonConfig.sharedSnakeCaseMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService,
                        fastReconcileProps(),
                        mock(RunSnapshotService.class));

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
                new RunStreamService.SseSession(emitter, "run_1", "ses_1", "usr_1", 0L, 0L);

        boolean resumed = sseService.tryResumeFromCursor(session, "v1:strminst_1:2-0");
        assertTrue(resumed);
        assertEquals("2-0", session.lastRedisId);
        assertEquals(10L, session.cursor);
        assertEquals(10L, session.lastSnapshotEventSeq);
        assertEquals(2, frames.size());
        assertTrue(frames.get(0).contains("event:stream_resumed"));
        assertTrue(frames.get(1).contains("event:snapshot"));
        assertTrue(frames.get(1).contains("\"snapshot_mode\":\"reconcile\""));
        assertTrue(frames.get(1).contains("\"saved_reasoning_rounds\":[1]"));
        assertTrue(frames.get(1).contains("\"sequence\":9"));
        assertTrue(frames.get(1).contains("\"sequence\":10"));
    }

    @Test
    void xReadBatchSkipsDuplicateRunEventReplayWhenCursorAlreadyAdvanced() throws Exception {
        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        JacksonConfig.sharedSnakeCaseMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService,
                        fastReconcileProps(),
                        mock(RunSnapshotService.class));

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
                new RunStreamService.SseSession(emitter, "run_1", "ses_1", "usr_1", 2L, 3L);
        session.status = RunModels.STATUS_RUNNING;
        session.streamInstanceId = "strminst_1";

        RunEventEntity ev4 = new RunEventEntity();
        ev4.setId("evt_4");
        ev4.setRunId("run_1");
        ev4.setSessionId("ses_1");
        ev4.setSequence(4L);
        ev4.setType(RunEventType.RUN_STARTED);
        ev4.setPayload(Map.of());
        ev4.setCreatedAt(now);

        RunEventEntity ev5 = new RunEventEntity();
        ev5.setId("evt_5");
        ev5.setRunId("run_1");
        ev5.setSessionId("ses_1");
        ev5.setSequence(5L);
        ev5.setType(RunEventType.RUN_STARTED);
        ev5.setPayload(Map.of());
        ev5.setCreatedAt(now);

        when(runEventMapper.listAfterSequence("run_1", "ses_1", 3L, 100)).thenReturn(List.of(ev4, ev5));

        byte[] keyBytes = RunStreamProtocol.streamKey("run_1").getBytes(StandardCharsets.UTF_8);
        ByteRecord eventRec4 =
                StreamRecords.rawBytes(
                                Map.of(
                                        "kind".getBytes(StandardCharsets.UTF_8),
                                        "run_event".getBytes(StandardCharsets.UTF_8),
                                        "sequence".getBytes(StandardCharsets.UTF_8),
                                        "4".getBytes(StandardCharsets.UTF_8)))
                        .withStreamKey(keyBytes)
                        .withId(RecordId.of("100-0"));
        ByteRecord eventRec5 =
                StreamRecords.rawBytes(
                                Map.of(
                                        "kind".getBytes(StandardCharsets.UTF_8),
                                        "run_event".getBytes(StandardCharsets.UTF_8),
                                        "sequence".getBytes(StandardCharsets.UTF_8),
                                        "5".getBytes(StandardCharsets.UTF_8)))
                        .withStreamKey(keyBytes)
                        .withId(RecordId.of("101-0"));

        boolean needRebootstrap =
                sseService.processXReadBatch(session, List.of(eventRec4, eventRec5));
        assertFalse(needRebootstrap);
        assertEquals(2, frames.size());
        assertEquals(5L, session.cursor);
        verify(runEventMapper, org.mockito.Mockito.times(1))
                .listAfterSequence("run_1", "ses_1", 3L, 100);
        verify(runEventMapper, org.mockito.Mockito.never())
                .listAfterSequence("run_1", "ses_1", 5L, 100);
    }

    @Test
    void buildReconcileSnapshotPayloadOmitsMessagesAndEventsWithoutQueryingHistory() {
        RunStreamService sseService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        JacksonConfig.sharedSnakeCaseMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionService,
                        fastReconcileProps(),
                        mock(RunSnapshotService.class));

        RunEntity running = new RunEntity();
        running.setId("run_rec");
        running.setSessionId("ses_1");
        running.setStatus(RunModels.STATUS_RUNNING);
        running.setEventSequence(7L);
        running.setHasReasoning(true);
        when(runMapper.listByParentRunId("run_rec")).thenReturn(List.of());

        Map<String, Object> payload =
                sseService.buildReconcileSnapshotPayload(
                        running, true, null, List.of(1, 2), "strminst_1");

        assertEquals("reconcile", payload.get("snapshot_mode"));
        assertEquals("running", payload.get("status"));
        assertEquals(7L, payload.get("event_sequence"));
        assertEquals(List.of(1, 2), payload.get("saved_reasoning_rounds"));
        assertFalse(payload.containsKey("messages"));
        assertFalse(payload.containsKey("events"));
        verify(conversationMessageMapper, org.mockito.Mockito.never())
                .listMainRunMessages(any(), any(), org.mockito.Mockito.anyInt());
        verify(runEventMapper, org.mockito.Mockito.never())
                .listAfterSequence(any(), any(), org.mockito.Mockito.anyLong(), org.mockito.Mockito.anyInt());
    }
}
