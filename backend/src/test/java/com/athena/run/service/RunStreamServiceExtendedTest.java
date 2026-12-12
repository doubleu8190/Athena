package com.athena.run.service;

import com.athena.run.enums.RunEventType;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.config.RedisStreamConfig.BlockingRedisConnectionProvider;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class RunStreamServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private RunMapper runMapper;
    private RunEventMapper runEventMapper;
    private RunReasoningMapper runReasoningMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private SubagentProjectionService subagentProjectionService;
    private RunEventPublisher eventPublisher;
    private ObjectMapper objectMapper;
    private Clock clock;

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        runReasoningMapper = mock(RunReasoningMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        subagentProjectionService = mock(SubagentProjectionService.class);
        eventPublisher = mock(RunEventPublisher.class);
        objectMapper = new ObjectMapper();
        clock = Clock.fixed(NOW, ZoneOffset.UTC);

        when(subagentProjectionService.projectForParentRun(any()))
                .thenReturn(new SubagentProjectionBundle(List.of(), List.of(), List.of()));
        when(conversationMessageMapper.listMainRunMessages(any(), any(), anyInt()))
                .thenReturn(List.of());
        when(runEventMapper.listAfterSequence(any(), any(), anyLong(), anyInt()))
                .thenReturn(List.of());
        when(runReasoningMapper.listRoundNumbers(any())).thenReturn(List.of());
    }

    private static RunEntity run(RunStatus status, long seq) {
        RunEntity r = new RunEntity();
        r.setId("run_1");
        r.setSessionId("ses_1");
        r.setOwnerId("usr_1");
        r.setStatus(status);
        r.setEventSequence(seq);
        r.setExecutionEpoch(1L);
        r.setHasReasoning(true);
        return r;
    }

    private AthenaProperties fastProps() {
        AthenaProperties props = new AthenaProperties();
        props.getRunStream().setReconcileIntervalMs(60L);
        props.getRunStream().setReadBlockMs(100L);
        props.getRunStream().setHeartbeatIntervalMs(10_000L);
        return props;
    }

    @Test
    void buildSnapshotPayload_computesRealCompletenessFlagsAndHandlesNotFound() {
        RunStreamService service =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        objectMapper,
                        clock,
                        subagentProjectionService,
                        fastProps(),
                        mock(RunSnapshotService.class));

        when(runMapper.selectByIdSessionOwner("missing", "ses_1", "usr_1")).thenReturn(null);
        assertThatThrownBy(() -> service.streamRun("ses_1", "usr_1", "missing", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_not_found");

        ConversationMessageEntity msg1 = new ConversationMessageEntity();
        msg1.setId("msg_a");
        msg1.setSessionId("ses_1");
        msg1.setRole(ConversationMessageRole.ASSISTANT);
        msg1.setStatus(ConversationMessageStatus.COMPLETED);
        msg1.setSequence(2L);
        msg1.setRunId("run_1");
        msg1.setParts(MessagePart.textParts("hello"));
        msg1.setCreatedAt(NOW);
        msg1.setCompletedAt(NOW);
        when(conversationMessageMapper.listMainRunMessages("ses_1", null, 201))
                .thenReturn(List.of(msg1));

        RunEventEntity ev = new RunEventEntity();
        ev.setId("ev_1");
        ev.setRunId("run_1");
        ev.setSessionId("ses_1");
        ev.setSequence(1L);
        ev.setType(RunEventType.RUN_COMPLETED);
        ev.setPayload(Map.of("ok", true));
        ev.setCreatedAt(NOW);
        when(runEventMapper.listAfterSequence("run_1", "ses_1", 0L, 501))
                .thenReturn(List.of(ev));

        RunEntity completed = run(RunModels.STATUS_COMPLETED, 1L);
        Map<String, Object> snap =
                service.buildSnapshotPayload(
                        completed, "ses_1", "reset", true, null, List.of(), "strminst_1");
        assertThat(snap.get("assistant_message_id")).isEqualTo("msg_a");
        assertThat(snap.get("status")).isEqualTo("completed");
        assertThat(snap.get("messages_complete")).isEqualTo(true);
        assertThat(snap.get("events_complete")).isEqualTo(true);

        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenReturn(completed);
        SseEmitter emitter = service.streamRun("ses_1", "usr_1", "run_1", null);
        assertThat(emitter).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamRun_reconcileWithoutRedisAndBlockingConnectionCleanup() throws Exception {
        // 1. No-Redis DB reconcile fallback path
        RunStreamService dbService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        (StringRedisTemplate) null,
                        (BlockingRedisConnectionProvider) null,
                        eventPublisher,
                        objectMapper,
                        clock,
                        subagentProjectionService,
                        fastProps(),
                        mock(RunSnapshotService.class));

        AtomicInteger calls = new AtomicInteger(0);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1"))
                .thenAnswer(
                        inv -> {
                            int c = calls.getAndIncrement();
                            if (c <= 1) return run(RunModels.STATUS_RUNNING, 1L);
                            return run(RunModels.STATUS_COMPLETED, 2L);
                        });

        SseEmitter dbEmitter = dbService.streamRun("ses_1", "usr_1", "run_1", null);
        assertThat(dbEmitter).isNotNull();
        Thread.sleep(250);
        verify(eventPublisher, atLeastOnce()).applyTerminalRetention("run_1");

        // 2. Blocking connection is closed on terminal transition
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
                                RunStreamProtocol.FIELD_EPOCH_START_ID, "100-0",
                                RunStreamProtocol.FIELD_COMPLETENESS, "complete"));
        when(streamOps.reverseRange(any(String.class), any(Range.class), any(Limit.class)))
                .thenReturn(List.of());

        BlockingRedisConnectionProvider blockingProvider =
                mock(BlockingRedisConnectionProvider.class);
        RedisConnection blockingConn = mock(RedisConnection.class);
        RedisStreamCommands streamCmds = mock(RedisStreamCommands.class);
        when(blockingProvider.getConnection()).thenReturn(blockingConn);
        when(blockingConn.streamCommands()).thenReturn(streamCmds);
        when(streamCmds.xRead(any(), any())).thenReturn(List.of());

        AtomicInteger redisCalls = new AtomicInteger(0);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1"))
                .thenAnswer(
                        inv -> {
                            int c = redisCalls.getAndIncrement();
                            if (c <= 1) return run(RunModels.STATUS_RUNNING, 1L);
                            return run(RunModels.STATUS_FAILED, 2L);
                        });

        RunStreamService redisService =
                new RunStreamService(
                        runMapper,
                        runEventMapper,
                        runReasoningMapper,
                        conversationMessageMapper,
                        redisTemplate,
                        blockingProvider,
                        eventPublisher,
                        objectMapper,
                        clock,
                        subagentProjectionService,
                        fastProps(),
                        mock(RunSnapshotService.class));
        SseEmitter redisEmitter = redisService.streamRun("ses_1", "usr_1", "run_1", null);
        assertThat(redisEmitter).isNotNull();
        Thread.sleep(300);
        verify(blockingConn, atLeastOnce()).close();
    }
}
