package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class RunStreamServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private RunMapper runMapper;
    private RunEventMapper runEventMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private SubagentProjectionService subagentProjectionService;
    private ObjectMapper objectMapper;
    private Clock clock;

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        subagentProjectionService = mock(SubagentProjectionService.class);
        objectMapper = new ObjectMapper();
        clock = Clock.fixed(NOW, ZoneOffset.UTC);

        when(subagentProjectionService.projectForParentRun(any()))
                .thenReturn(new SubagentProjectionBundle(List.of(), List.of(), List.of()));
        when(conversationMessageMapper.listMainRunMessages(any(), any(), anyInt())).thenReturn(List.of());
        when(runEventMapper.listAfterSequence(any(), any(), anyLong(), anyInt())).thenReturn(List.of());
    }

    private static RunEntity run(String status, long seq) {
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

    @Test
    void buildSnapshotPayload_andStreamRun_notFoundAndImmediateTerminal() throws Exception {
        @SuppressWarnings("unchecked")
        ObjectProvider<RedisMessageListenerContainer> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        RunStreamService service = new RunStreamService(
                runMapper, runEventMapper, conversationMessageMapper, provider, objectMapper, clock, subagentProjectionService);

        when(runMapper.selectByIdSessionOwner("missing", "ses_1", "usr_1")).thenReturn(null);
        assertThatThrownBy(() -> service.streamRun("ses_1", "usr_1", "missing", 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_not_found");

        ConversationMessageEntity msg1 = new ConversationMessageEntity();
        msg1.setId("msg_a");
        msg1.setSessionId("ses_1");
        msg1.setRole("assistant");
        msg1.setStatus("completed");
        msg1.setSequence(2L);
        msg1.setRunId("run_1");
        msg1.setParts(List.of(Map.of("type", "text", "text", "hello")));
        msg1.setCreatedAt(NOW);
        msg1.setCompletedAt(NOW);
        when(conversationMessageMapper.listMainRunMessages("ses_1", null, 200)).thenReturn(List.of(msg1));

        RunEventEntity ev = new RunEventEntity();
        ev.setId("ev_1");
        ev.setRunId("run_1");
        ev.setSessionId("ses_1");
        ev.setSequence(1L);
        ev.setType("run_completed");
        ev.setPayload(Map.of("ok", true));
        ev.setCreatedAt(NOW);
        when(runEventMapper.listAfterSequence("run_1", "ses_1", 0L, 500)).thenReturn(List.of(ev));

        RunEntity completed = run(RunModels.STATUS_COMPLETED, 1L);
        Map<String, Object> snap = service.buildSnapshotPayload(completed, "ses_1");
        assertThat(snap.get("assistant_message_id")).isEqualTo("msg_a");
        assertThat(snap.get("status")).isEqualTo(RunModels.STATUS_COMPLETED);

        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenReturn(completed);
        SseEmitter emitter = service.streamRun("ses_1", "usr_1", "run_1", 0);
        assertThat(emitter).isNotNull();
        Thread.sleep(150);
    }

    @Test
    void streamRun_dbPollTransitionAndRedisPubSubCleanup() throws Exception {
        // 1. DB poll path: queued -> running -> waiting_for_subagents -> completed
        RunStreamService dbService = new RunStreamService(
                runMapper, runEventMapper, conversationMessageMapper, (RedisMessageListenerContainer) null, objectMapper, clock, subagentProjectionService);

        AtomicInteger calls = new AtomicInteger(0);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenAnswer(inv -> {
            int c = calls.getAndIncrement();
            if (c <= 1) return run(RunModels.STATUS_RUNNING, 1L);
            if (c == 2) return run(RunModels.STATUS_WAITING_FOR_SUBAGENTS, 2L);
            return run(RunModels.STATUS_COMPLETED, 3L);
        });
        RunEventEntity ev2 = new RunEventEntity();
        ev2.setId("ev_2");
        ev2.setRunId("run_1");
        ev2.setSessionId("ses_1");
        ev2.setSequence(2L);
        ev2.setType("step");
        ev2.setPayload(Map.of());
        ev2.setCreatedAt(NOW);
        when(runEventMapper.listAfterSequence("run_1", "ses_1", 1L, 100)).thenReturn(List.of(ev2));
        when(runEventMapper.listAfterSequence("run_1", "ses_1", 2L, 100)).thenReturn(List.of());

        SseEmitter dbEmitter = dbService.streamRun("ses_1", "usr_1", "run_1", 0);
        assertThat(dbEmitter).isNotNull();
        Thread.sleep(900);

        // 2. Redis PubSub path with message delivery and removal
        RedisMessageListenerContainer redis = mock(RedisMessageListenerContainer.class);
        when(redis.isRunning()).thenReturn(true);
        doAnswer(inv -> {
            MessageListener listener = inv.getArgument(0);
            String delta = objectMapper.writeValueAsString(Map.of(
                    "ephemeral", true,
                    "type", "text_delta",
                    "payload", Map.of("text", "hi")));
            listener.onMessage(new DefaultMessage("ch".getBytes(StandardCharsets.UTF_8), delta.getBytes(StandardCharsets.UTF_8)), null);
            return null;
        }).when(redis).addMessageListener(any(MessageListener.class), any(ChannelTopic.class));

        AtomicInteger redisCalls = new AtomicInteger(0);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenAnswer(inv -> {
            int c = redisCalls.getAndIncrement();
            if (c <= 1) return run(RunModels.STATUS_RUNNING, 1L);
            return run(RunModels.STATUS_FAILED, 2L);
        });

        RunStreamService redisService = new RunStreamService(
                runMapper, runEventMapper, conversationMessageMapper, redis, objectMapper, clock, subagentProjectionService);
        SseEmitter redisEmitter = redisService.streamRun("ses_1", "usr_1", "run_1", 0);
        assertThat(redisEmitter).isNotNull();
        Thread.sleep(500);
        verify(redis, atLeastOnce()).removeMessageListener(any(MessageListener.class), any(ChannelTopic.class));

        // 3. Redis subscribe failure fallback + missing run mid-stream
        doThrow(new RuntimeException("redis down")).when(redis).addMessageListener(any(), any(ChannelTopic.class));
        AtomicInteger gapCalls = new AtomicInteger(0);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenAnswer(inv -> {
            int c = gapCalls.getAndIncrement();
            return c == 0 ? run(RunModels.STATUS_RUNNING, 1L) : null;
        });
        redisService.streamRun("ses_1", "usr_1", "run_1", 0);
        Thread.sleep(200);
    }
}
