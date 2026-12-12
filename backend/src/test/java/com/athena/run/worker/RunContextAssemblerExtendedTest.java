package com.athena.run.worker;


import com.athena.llm.enums.TokenizerEncoding;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.preference.service.PreferenceService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.entity.SessionContextSummaryEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextSummaryMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RunContextAssemblerExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void skillCatalog_compression_subagentAndToolArgsResolution() {
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        ConversationMessageMapper convMapper = mock(ConversationMessageMapper.class);
        ExecutionMessageMapper execMapper = mock(ExecutionMessageMapper.class);
        RunToolCallMapper tcMapper = mock(RunToolCallMapper.class);
        SessionContextSummaryMapper summaryMapper = mock(SessionContextSummaryMapper.class);
        SystemPromptVersionMapper sysPromptMapper = mock(SystemPromptVersionMapper.class);
        ModelProfileService modelProfileService = mock(ModelProfileService.class);
        TokenCounter tokenCounter = mock(TokenCounter.class);
        OpenAiStreamingClient llmClient = mock(OpenAiStreamingClient.class);
        SkillService skillService = mock(SkillService.class);

        com.athena.memory.service.MemoryService memoryService = mock(com.athena.memory.service.MemoryService.class);
        when(memoryService.buildMemoryPromptSections(any(), any(), any(), any()))
                .thenReturn(com.athena.memory.service.MemoryService.MemoryPromptSections.empty());
        RunContextAssembler assembler = new RunContextAssembler(
                projectMapper, convMapper, execMapper, tcMapper, summaryMapper, sysPromptMapper,
                mock(PreferenceService.class), modelProfileService, tokenCounter, llmClient, Clock.fixed(NOW, ZoneOffset.UTC),
                mock(UserMapper.class), mock(OrgService.class), skillService,
                memoryService, mock(com.athena.run.service.RunMidCompactionCheckpointStore.class));

        // 1. Skill catalog from skillService + project defaultSkillIds
        SessionEntity session = new SessionEntity();
        session.setId("ses_1");
        session.setProjectId("proj_1");
        ProjectEntity project = new ProjectEntity();
        project.setId("proj_1");
        project.setDefaultSkillIds(List.of("sk_1"));
        when(projectMapper.selectById("proj_1")).thenReturn(project);

        SkillEntity sk1 = new SkillEntity();
        sk1.setId("sk_1");
        sk1.setSlug("payroll-check");
        sk1.setCurrentVersionId("sv_1");
        SkillEntity sk2 = new SkillEntity();
        sk2.setId("sk_2");
        sk2.setSlug("tax-helper");
        sk2.setCurrentVersionId("sv_2");
        SkillVersionEntity sv1 = new SkillVersionEntity();
        sv1.setManifest(new SkillManifest(1, "payroll-check", "发薪检查", "检查发薪异常", List.of(), "", List.of(), List.of()));
        SkillVersionEntity sv2 = new SkillVersionEntity();
        sv2.setManifest(new SkillManifest(1, "tax-helper", "税务助手", "个税计算", List.of(), "", List.of(), List.of()));
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(sk1, sk2));
        when(skillService.getVersionEntity("sv_1")).thenReturn(sv1);
        when(skillService.getVersionEntity("sv_2")).thenReturn(sv2);

        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setSessionId("ses_1");
        run.setOwnerId("usr_1");
        run.setContextCutoffSequence(10L);
        run.setCompressionPolicyVersionId("cmpol_1");
        String prompt = assembler.buildSystemPrompt(run, session);
        assertThat(prompt).contains("发薪检查").contains("税务助手").contains("本次已选").contains("其他可用技能");

        // 2. Context compression triggered -> inserts summary
        LlmCompressionPolicyVersionEntity policy = new LlmCompressionPolicyVersionEntity();
        policy.setId("cmpol_1");
        policy.setCompressionModelProfileId("llmprof_comp");
        policy.setTriggerTokens(10L);
        policy.setSummaryTokenCap(500L);
        when(modelProfileService.getCompressionPolicyEntity("cmpol_1")).thenReturn(policy);
        RuntimeModelProfile runtime = new RuntimeModelProfile(
                "llmprof_comp", "Comp", "https://api.test/v1", "gpt-4o-mini", "sk-1",
                128000, TokenizerEncoding.O200K_BASE, true, true, true, 1024, 30, 60, 2, 0.1, false, 1);
        when(modelProfileService.resolveRuntimeCredentials("llmprof_comp")).thenReturn(runtime);

        ConversationMessageEntity m1 = new ConversationMessageEntity();
        m1.setRole(ConversationMessageRole.USER); m1.setSequence(1L); m1.setParts(MessagePart.textParts("q1"));
        ConversationMessageEntity m2 = new ConversationMessageEntity();
        m2.setRole(ConversationMessageRole.ASSISTANT); m2.setSequence(2L); m2.setParts(MessagePart.textParts("a1"));
        ConversationMessageEntity m3 = new ConversationMessageEntity();
        m3.setRole(ConversationMessageRole.USER); m3.setSequence(3L); m3.setParts(MessagePart.textParts("q2"));
        when(convMapper.selectList(any())).thenReturn(List.of(m1, m2, m3));
        when(tokenCounter.countTokens(any(), any())).thenReturn(50);
        when(tokenCounter.countMessageTokens(any(), any(), any())).thenReturn(50);
        when(llmClient.complete(any(), any())).thenReturn(new CompleteResult("Summary text", null, null));

        List<ChatMessage> msgs = assembler.buildContextMessagesWithCompression(run, runtime, session, prompt);
        assertThat(msgs).isNotEmpty();
        verify(summaryMapper).insert(any(SessionContextSummaryEntity.class));

        // 3. Compression interrupted propagates LlmClientException
        when(llmClient.complete(any(), any())).thenThrow(new LlmClientException("llm_interrupted", 0, "interrupted", null));
        assertThatThrownBy(() -> assembler.buildContextMessagesWithCompression(run, runtime, session, prompt))
                .isInstanceOf(LlmClientException.class);

        // 4. resolveCallArgumentsJson
        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setCallMessageId("em_1");
        tc.setProtocolToolCallId("call_1");
        ExecutionMessageEntity em = new ExecutionMessageEntity();
        em.setParts(List.of(MessagePart.toolCalls(List.of(
                OpenAiToolCall.function("call_1", "fn", "{\"k\":1}")))));
        when(execMapper.selectById("em_1")).thenReturn(em);
        assertThat(assembler.resolveCallArgumentsJson(tc)).isEqualTo("{\"k\":1}");
        assertThat(assembler.resolveCallArgumentsJson(null)).isEqualTo("{}");
    }
}
