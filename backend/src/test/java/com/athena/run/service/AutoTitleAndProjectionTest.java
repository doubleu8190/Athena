package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AutoTitleAndProjectionTest {

    @Test
    void autoTitleService_fallbackAndAsyncSchedule() throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        ModelProfileService profileService = mock(ModelProfileService.class);
        OpenAiStreamingClient llmClient = mock(OpenAiStreamingClient.class);
        AutoTitleService service = new AutoTitleService(sessionMapper, profileService, llmClient);

        assertThat(AutoTitleService.fallbackTitleFromMessage(null)).isEmpty();
        assertThat(AutoTitleService.fallbackTitleFromMessage("  ")).isEmpty();
        assertThat(AutoTitleService.fallbackTitleFromMessage("Hello\n\tworld\u0000!")).isEqualTo("Hello world!");
        assertThat(AutoTitleService.fallbackTitleFromMessage("一".repeat(30))).hasSize(AutoTitleService.AUTO_TITLE_FALLBACK_MAX_CHARS);

        // scheduleAutoTitleIfEmpty ignores blank input
        service.scheduleAutoTitleIfEmpty("u1", "s1", "p1", "  ");
        verify(sessionMapper, never()).selectById(any());

        SessionEntity session = new SessionEntity();
        session.setId("s1");
        session.setOwnerId("u1");
        when(sessionMapper.selectById("s1")).thenReturn(session);
        when(profileService.resolveRuntimeCredentials("p1")).thenThrow(new RuntimeException("no key"));

        CountDownLatch latch = new CountDownLatch(1);
        when(sessionMapper.setTitleIfEmpty("u1", "s1", "帮我分析季度财报")).thenAnswer(inv -> {
            latch.countDown();
            return 1;
        });

        service.scheduleAutoTitleIfEmpty("u1", "s1", "p1", "帮我分析季度财报");
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void subagentProjectionService_projectsInputInteractions() {
        RunMapper runMapper = mock(RunMapper.class);
        RunToolCallMapper toolCallMapper = mock(RunToolCallMapper.class);
        RunInputRequestMapper inputRequestMapper = mock(RunInputRequestMapper.class);
        ConversationMessageMapper msgMapper = mock(ConversationMessageMapper.class);
        ToolCallProjectionHelper helper = mock(ToolCallProjectionHelper.class);

        SubagentProjectionService service = new SubagentProjectionService(
                runMapper, toolCallMapper, inputRequestMapper, msgMapper, helper, mock(RunSnapshotService.class));

        assertThat(service.projectInputInteractions(null)).isEmpty();
        when(inputRequestMapper.listByRunId("run_empty")).thenReturn(List.of());
        assertThat(service.projectInputInteractions("run_empty")).isEmpty();

        RunInputRequestEntity req = new RunInputRequestEntity();
        req.setId("req_1");
        req.setStatus(RunInputRequestStatus.ANSWERED);
        req.setQuestionMessageId("msg_q");
        req.setAnswerMessageId("msg_a");
        req.setCreatedAt(Instant.parse("2026-12-05T10:00:00Z"));
        req.setAnsweredAt(Instant.parse("2026-12-05T10:01:00Z"));
        when(inputRequestMapper.listByRunId("run_1")).thenReturn(List.of(req));

        ConversationMessageEntity qMsg = new ConversationMessageEntity();
        qMsg.setParts(MessagePart.textParts("Which region?"));
        ConversationMessageEntity aMsg = new ConversationMessageEntity();
        aMsg.setParts(MessagePart.textParts("APAC"));
        when(msgMapper.selectById("msg_q")).thenReturn(qMsg);
        when(msgMapper.selectById("msg_a")).thenReturn(aMsg);

        List<RunInputInteractionResponse> interactions = service.projectInputInteractions("run_1");
        assertThat(interactions).hasSize(1);
        assertThat(interactions.get(0).questionText()).isEqualTo("Which region?");
        assertThat(interactions.get(0).answerText()).isEqualTo("APAC");
    }
}
