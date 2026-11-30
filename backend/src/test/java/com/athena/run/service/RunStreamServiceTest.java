package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.model.RunModels;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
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
                        Clock.fixed(now, ZoneOffset.UTC));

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
}
