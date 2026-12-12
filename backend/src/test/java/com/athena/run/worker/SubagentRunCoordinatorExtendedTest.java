package com.athena.run.worker;



import com.athena.access.enums.VisibilityScope;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.service.AccessPolicyService;
import com.athena.common.TestTransactionTemplates;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SubagentRunCoordinatorExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void prepare_notify_cancelPending_andBackfillBranches() {
        RunMapper runMapper = mock(RunMapper.class);
        RunToolCallMapper tcMapper = mock(RunToolCallMapper.class);
        RunInputRequestMapper inputMapper = mock(RunInputRequestMapper.class);
        ExecutionMessageMapper execMapper = mock(ExecutionMessageMapper.class);
        SubagentMapper subagentMapper = mock(SubagentMapper.class);
        AccessPolicyService accessPolicy = mock(AccessPolicyService.class);
        ModelProfileService modelService = mock(ModelProfileService.class);
        RunEventPublisher publisher = mock(RunEventPublisher.class);

        ExecutionMessageWriter writer = new ExecutionMessageWriter(execMapper, TestTransactionTemplates.passthrough());
        SubagentRunCoordinator coordinator = new SubagentRunCoordinator(
                runMapper, tcMapper, inputMapper, execMapper, writer,
                subagentMapper, accessPolicy, modelService, publisher,
                Clock.fixed(NOW, ZoneOffset.UTC), TestTransactionTemplates.passthrough(),
                mock(com.athena.run.service.RunSnapshotService.class));

        // 1. prepareSubagentDispatch error branches
        assertThat(coordinator.prepareSubagentDispatch(null, "{}").valid()).isFalse();

        RunEntity deepParent = new RunEntity();
        deepParent.setDepth(SubagentModels.MAX_SUBAGENT_DEPTH);
        assertThat(coordinator.prepareSubagentDispatch(deepParent, "{}").failure().errorCode())
                .isEqualTo("subagent_max_depth_exceeded");

        RunEntity parent = new RunEntity();
        parent.setId("run_p"); parent.setSessionId("ses_1"); parent.setOwnerId("usr_1");
        parent.setDepth(0); parent.setModelProfileId("llmprof_1");
        parent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);

        assertThat(coordinator.prepareSubagentDispatch(parent, "{}").failure().errorCode())
                .isEqualTo("subagent_dispatch_invalid");

        when(subagentMapper.selectOne(any())).thenReturn(null);
        assertThat(coordinator.prepareSubagentDispatch(parent, "{\"subagent_slug\":\"sa\",\"task\":\"do it\"}").failure().errorCode())
                .isEqualTo("subagent_not_found");

        SubagentEntity sa = new SubagentEntity();
        sa.setId("sa_1"); sa.setSlug("researcher"); sa.setName("Researcher");
        sa.setVisibilityScope(VisibilityScope.COMPANY);
        sa.setAllowedToolIds(List.of("builtin_knowledge_search", "dispatch_subagents"));
        when(subagentMapper.selectOne(any())).thenReturn(sa);
        when(accessPolicy.canReadTarget(eq("usr_1"), any())).thenReturn(false);
        assertThat(coordinator.prepareSubagentDispatch(parent, "{\"subagent_slug\":\"researcher\",\"task\":\"do it\"}").failure().errorCode())
                .isEqualTo("subagent_not_found");

        when(accessPolicy.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelService.buildModelSnapshot("llmprof_1"))
                .thenThrow(new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found"));
        assertThat(coordinator.prepareSubagentDispatch(parent, "{\"subagent_slug\":\"researcher\",\"task\":\"do it\"}").failure().errorCode())
                .isEqualTo("llm_model_profile_not_found");

        ModelSnapshot snap = new ModelSnapshot("llmprof_1", "M", "gpt-4o", "G", false, 1, 128000, TokenizerEncoding.O200K_BASE, true, true, true, 4096, 60, 300, 4, 0.7);
        org.mockito.Mockito.doReturn(snap).when(modelService).buildModelSnapshot("llmprof_1");
        PreparedSubagentDispatch ok = coordinator.prepareSubagentDispatch(parent, "{\"subagent_slug\":\"researcher\",\"task\":\"analyze data\"}");
        assertThat(ok.valid()).isTrue();
        assertThat(ok.allowedToolIds()).containsExactly("builtin_knowledge_search");

        // 2. notifyParentSubagentStatusChanged & cancelPendingDispatches
        RunEntity sub = new RunEntity();
        sub.setId("sub_1"); sub.setParentRunId("run_p"); sub.setSessionId("ses_1");
        sub.setParentProtocolToolCallId("call_1"); sub.setSubagentSlug("researcher"); sub.setSubagentName("Researcher");
        coordinator.notifyParentSubagentStatusChanged(sub, RunModels.STATUS_RUNNING);
        verify(publisher).publish(eq("run_p"), eq("ses_1"), eq(RunEventType.SUBAGENT_STATUS_CHANGED), any());

        RunToolCallEntity pendingCall = new RunToolCallEntity();
        pendingCall.setId("tc_p"); pendingCall.setProtocolToolCallId("call_p"); pendingCall.setStatus(RunToolCallStatus.EXECUTING);
        coordinator.cancelPendingDispatches(List.of(new PendingSubagentDispatch(pendingCall, ok, true)));
        assertThat(pendingCall.getStatus()).isEqualTo(RunToolCallStatus.CANCELLED);

        // 3. onSubRunTerminal backfill branches: timeout, max_llm_requests, cancelled, completed via last assistant message
        when(runMapper.selectByIdForUpdate("run_p")).thenReturn(parent);
        when(runMapper.countActiveChildrenByParentRunId("run_p")).thenReturn(1L);

        record TerminalScenario(RunStatus status, String errorCode) {}
        for (TerminalScenario scenario : List.of(
                new TerminalScenario(RunModels.STATUS_FAILED, "run_execution_timeout"),
                new TerminalScenario(RunModels.STATUS_FAILED, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                new TerminalScenario(RunModels.STATUS_FAILED, "other_err"),
                new TerminalScenario(RunModels.STATUS_CANCELLED, "run_cancelled"),
                new TerminalScenario(RunModels.STATUS_COMPLETED, null))) {
            RunToolCallEntity pCall = new RunToolCallEntity();
            pCall.setId("tc_1"); pCall.setProtocolToolCallId("call_1"); pCall.setStatus(RunToolCallStatus.EXECUTING);
            when(tcMapper.selectByRunAndCallIdForUpdate("run_p", "ses_1", "call_1")).thenReturn(pCall);
            ExecutionMessageEntity lastAsst = new ExecutionMessageEntity();
            lastAsst.setParts(MessagePart.textParts("Final answer"));
            when(execMapper.selectOne(any())).thenReturn(lastAsst);
            coordinator.onSubRunTerminal(sub, scenario.status(), null, scenario.errorCode());
        }
    }
}
