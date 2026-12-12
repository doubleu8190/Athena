package com.athena.run.service;


import com.athena.llm.enums.TokenizerEncoding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AutoTitleServiceTest {

    private SessionMapper sessionMapper;
    private ModelProfileService modelProfileService;
    private OpenAiStreamingClient llmClient;
    private AutoTitleService autoTitleService;

    @BeforeEach
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        modelProfileService = mock(ModelProfileService.class);
        llmClient = mock(OpenAiStreamingClient.class);
        autoTitleService = new AutoTitleService(sessionMapper, modelProfileService, llmClient);
    }

    @Test
    void sanitizesAndTruncatesTitleToAtMost20CharsAndUsesSetTitleIfEmpty() {
        SessionEntity untitled = new SessionEntity();
        untitled.setId("ses_1");
        untitled.setOwnerId("usr_1");
        untitled.setTitle(null);
        when(sessionMapper.selectById("ses_1")).thenReturn(untitled);

        when(modelProfileService.resolveRuntimeCredentials("llmprof_1"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "llmprof_1",
                                "GPT",
                                "https://api.openai.com/v1",
                                "gpt-4o",
                                "sk-1",
                                128000,
                                TokenizerEncoding.O200K_BASE,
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

        when(llmClient.complete(any(), any()))
                .thenReturn(
                        new CompleteResult(
                                "《这是一个超过了二十个字的超级长中文对话标题测试》。",
                                "stop",
                                new UsageInfo(10, 10, 20)));

        autoTitleService.generateAndApplyTitle("usr_1", "ses_1", "llmprof_1", "请帮我写一个Java后端");

        ArgumentCaptor<String> titleCaptor = ArgumentCaptor.forClass(String.class);
        verify(sessionMapper).setTitleIfEmpty(eq("usr_1"), eq("ses_1"), titleCaptor.capture());
        String saved = titleCaptor.getValue();
        assertTrue(saved.length() <= AutoTitleService.AUTO_TITLE_MAX_CHARS);
        assertEquals("这是一个超过了二十个字的超级长中文对话标", saved);
    }

    @Test
    void doesNotOverwriteExistingManualTitle() {
        SessionEntity manual = new SessionEntity();
        manual.setId("ses_2");
        manual.setOwnerId("usr_1");
        manual.setTitle("我的手工标题");
        when(sessionMapper.selectById("ses_2")).thenReturn(manual);

        autoTitleService.generateAndApplyTitle("usr_1", "ses_2", "llmprof_1", "随便问点什么");

        verify(llmClient, never()).complete(any(), any());
        verify(sessionMapper, never()).setTitleIfEmpty(any(), any(), any());
    }
}
