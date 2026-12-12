package com.athena.run.service;


import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.llm.enums.TokenizerEncoding;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.common.TestTransactionTemplates;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.mapper.RunEventMapper;
import com.athena.skill.service.SkillService;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RunServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SessionMapper sessionMapper;
    private RunMapper runMapper;
    private RunRequestMapper runRequestMapper;
    private RunEventMapper runEventMapper;
    private RunInputRequestMapper runInputRequestMapper;
    private RunToolCallMapper runToolCallMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private ExecutionMessageMapper executionMessageMapper;
    private SystemPromptSettingMapper systemPromptSettingMapper;
    private ModelProfileService modelProfileService;
    private RunEventPublisher eventPublisher;
    private McpToolMapper mcpToolMapper;
    private SubagentRunCoordinator coordinator;
    private RunService service;

    @BeforeEach
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        runMapper = mock(RunMapper.class);
        runRequestMapper = mock(RunRequestMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        runInputRequestMapper = mock(RunInputRequestMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        executionMessageMapper = mock(ExecutionMessageMapper.class);
        systemPromptSettingMapper = mock(SystemPromptSettingMapper.class);
        modelProfileService = mock(ModelProfileService.class);
        eventPublisher = mock(RunEventPublisher.class);
        mcpToolMapper = mock(McpToolMapper.class);
        coordinator = mock(SubagentRunCoordinator.class);

        ExecutionMessageWriter writer =
                new ExecutionMessageWriter(executionMessageMapper, TestTransactionTemplates.passthrough());
        ToolCallProjectionHelper helper =
                new ToolCallProjectionHelper(
                        executionMessageMapper,
                        mcpToolMapper,
                        new ToolApprovalFormatter(),
                        new ObjectMapper(),
                        mock(com.athena.tool.runtime.McpIdentityArgumentBinder.class));
        SubagentProjectionService projService =
                new SubagentProjectionService(
                        runMapper,
                        runToolCallMapper,
                        runInputRequestMapper,
                        conversationMessageMapper,
                        helper,
                        mock(RunSnapshotService.class));

        service = new RunService(
                sessionMapper,
                runMapper,
                runRequestMapper,
                runEventMapper,
                runInputRequestMapper,
                runToolCallMapper,
                conversationMessageMapper,
                writer,
                systemPromptSettingMapper,
                modelProfileService,
                eventPublisher,
                Clock.fixed(NOW, ZoneOffset.UTC),
                helper,
                projService,
                coordinator,
                mock(SkillService.class),
                mock(ProjectMapper.class),
                mock(RunSnapshotService.class));
    }

    private static SessionEntity activeSession() {
        SessionEntity s = new SessionEntity();
        s.setId("ses_1");
        s.setOwnerId("usr_1");
        s.setLastMessageSequence(2L);
        return s;
    }

    private static RunEntity failedRun(String id) {
        RunEntity r = new RunEntity();
        r.setId(id);
        r.setSessionId("ses_1");
        r.setOwnerId("usr_1");
        r.setStatus(RunModels.STATUS_FAILED);
        r.setDepth(0);
        r.setModelProfileId("llmprof_1");
        r.setTriggerMessageId("msg_1");
        r.setContextCutoffSequence(1L);
        r.setMainPromptVersionId("sysp_1");
        r.setCreatedAt(NOW);
        r.setUpdatedAt(NOW);
        return r;
    }

    @Test
    void listRuns_listEvents_andListToolCalls() {
        assertThatThrownBy(() -> service.listRuns("ses_1", "usr_1", null, 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_limit_invalid");

        when(sessionMapper.selectById("ses_1")).thenReturn(null);
        assertThatThrownBy(() -> service.listRuns("ses_1", "usr_1", null, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        when(sessionMapper.selectById("ses_1")).thenReturn(activeSession());
        RunEntity r1 = failedRun("run_1");
        RunEntity r2 = failedRun("run_2");
        when(runMapper.listRunsCursor("ses_1", "usr_1", null, null, 2)).thenReturn(List.of(r1, r2));
        RunListResponse runs = service.listRuns("ses_1", "usr_1", null, 1);
        assertThat(runs.items()).hasSize(1);
        assertThat(runs.nextCursor()).isNotBlank();

        // listEvents
        assertThatThrownBy(() -> service.listEvents("ses_1", "usr_1", "run_1", -1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_events_query_invalid");
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenReturn(null);
        assertThatThrownBy(() -> service.listEvents("ses_1", "usr_1", "run_1", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_not_found");

        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenReturn(r1);
        RunEventEntity ev1 = new RunEventEntity();
        ev1.setId("ev_1");
        ev1.setRunId("run_1");
        ev1.setSessionId("ses_1");
        ev1.setSequence(1L);
        ev1.setType(RunEventType.RUN_QUEUED);
        ev1.setCreatedAt(NOW);
        ev1.setPayload(Map.of());
        RunEventEntity ev2 = new RunEventEntity();
        ev2.setId("ev_2");
        ev2.setRunId("run_1");
        ev2.setSessionId("ses_1");
        ev2.setSequence(2L);
        ev2.setType(RunEventType.RUN_FAILED);
        ev2.setCreatedAt(NOW);
        ev2.setPayload(Map.of());
        when(runEventMapper.listAfterSequence("run_1", "ses_1", 0L, 2)).thenReturn(List.of(ev1, ev2));

        RunEventListResponse evResp = service.listEvents("ses_1", "usr_1", "run_1", 0L, 1);
        assertThat(evResp.items()).hasSize(1);
        assertThat(evResp.nextAfterSequence()).isEqualTo(1L);

        // listToolCalls
        assertThatThrownBy(() -> service.listToolCalls("ses_1", "usr_1", "run_1", -1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_tool_calls_query_invalid");

        RunToolCallEntity tc1 = new RunToolCallEntity();
        tc1.setId("tc_1");
        tc1.setProtocolToolCallId("call_1");
        tc1.setRunId("run_1");
        tc1.setSessionId("ses_1");
        tc1.setOrdinal(1L);
        tc1.setFunctionName("search");
        tc1.setToolKind(ToolKind.BUILTIN);
        tc1.setStatus(RunToolCallStatus.COMPLETED);
        tc1.setApprovalRequestedAt(NOW);
        RunToolCallEntity tc2 = new RunToolCallEntity();
        tc2.setId("tc_2");
        tc2.setProtocolToolCallId("call_2");
        tc2.setRunId("run_1");
        tc2.setSessionId("ses_1");
        tc2.setOrdinal(2L);
        tc2.setFunctionName("search");
        tc2.setToolKind(ToolKind.BUILTIN);
        tc2.setStatus(RunToolCallStatus.COMPLETED);
        tc2.setApprovalRequestedAt(NOW);
        when(runToolCallMapper.listAfterOrdinal("run_1", "ses_1", 0L, 2)).thenReturn(List.of(tc1, tc2));

        RunToolCallListResponse tcResp = service.listToolCalls("ses_1", "usr_1", "run_1", 0L, 1);
        assertThat(tcResp.items()).hasSize(1);
        assertThat(tcResp.nextAfterOrdinal()).isEqualTo(1L);
    }

    @Test
    void retryRun_coversValidationConflictsAndSuccess() {
        assertThatThrownBy(() -> service.retryRun("ses_1", "usr_1", "run_1", "as_1", new RunRetryRequest(" ", false)))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_input_invalid");

        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1")).thenReturn(activeSession());
        RunEntity src = failedRun("run_1");
        when(runMapper.selectByIdSessionOwnerForUpdate("run_1", "ses_1", "usr_1")).thenReturn(src);

        // Not latest
        RunEntity newer = failedRun("run_2");
        when(runMapper.selectLatestMainRun("ses_1", "usr_1")).thenReturn(newer);
        assertThatThrownBy(() -> service.retryRun("ses_1", "usr_1", "run_1", "as_1", new RunRetryRequest("req_1", false)))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_not_latest")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // Not failed
        src.setStatus(RunModels.STATUS_COMPLETED);
        when(runMapper.selectLatestMainRun("ses_1", "usr_1")).thenReturn(src);
        assertThatThrownBy(() -> service.retryRun("ses_1", "usr_1", "run_1", "as_1", new RunRetryRequest("req_1", false)))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_not_failed");

        // Active run exists
        src.setStatus(RunModels.STATUS_FAILED);
        when(sessionMapper.countActiveRuns("ses_1")).thenReturn(1L);
        assertThatThrownBy(() -> service.retryRun("ses_1", "usr_1", "run_1", "as_1", new RunRetryRequest("req_1", false)))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_has_active_run");

        // Unknown tool call requires confirmUnknown=true
        when(sessionMapper.countActiveRuns("ses_1")).thenReturn(0L);
        when(runToolCallMapper.countUnknownCalls("run_1")).thenReturn(1L);
        assertThatThrownBy(() -> service.retryRun("ses_1", "usr_1", "run_1", "as_1", new RunRetryRequest("req_1", false)))
                .isInstanceOf(DomainException.class)
                .hasMessage("tool_retry_confirmation_required");

        // Success with confirmUnknown=true
        ModelSnapshot snap = new ModelSnapshot(
                "llmprof_1", "GPT-4o", "gpt-4o", "General", true, 1, 128000, TokenizerEncoding.O200K_BASE, true, true, true, 4096, 60, 300, 4, 0.7);
        when(modelProfileService.buildModelSnapshot("llmprof_1")).thenReturn(snap);
        when(runMapper.selectByIdSessionOwner(any(), eq("ses_1"), eq("usr_1"))).thenAnswer(inv -> {
            RunEntity created = new RunEntity();
            created.setId(inv.getArgument(0));
            created.setSessionId("ses_1");
            created.setOwnerId("usr_1");
            created.setStatus(RunModels.STATUS_QUEUED);
            created.setRetryOfRunId("run_1");
            created.setTriggerMessageId("msg_1");
            created.setModelProfileId("llmprof_1");
            created.setQueuedAt(NOW);
            created.setCreatedAt(NOW);
            created.setUpdatedAt(NOW);
            return created;
        });

        RunResponse retried = service.retryRun("ses_1", "usr_1", "run_1", "as_1", new RunRetryRequest("req_2", true));
        assertThat(retried.status()).isEqualTo(RunModels.STATUS_QUEUED);
        assertThat(retried.retryOfRunId()).isEqualTo("run_1");
        verify(runMapper).insert(any(RunEntity.class));
        verify(eventPublisher).publish(any(), eq("ses_1"), eq(RunEventType.RUN_QUEUED), any());
    }
}
