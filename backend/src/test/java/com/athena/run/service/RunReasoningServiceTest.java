package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunReasoningMapper.RoundRow;
import com.athena.run.service.RunReasoningService.ReasoningPage;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RunReasoningServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private RunMapper runMapper;
    private RunReasoningMapper reasoningMapper;
    private SessionMapper sessionMapper;
    private RunEventPublisher eventPublisher;
    private RunReasoningService service;

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        reasoningMapper = mock(RunReasoningMapper.class);
        sessionMapper = mock(SessionMapper.class);
        eventPublisher = mock(RunEventPublisher.class);
        service = new RunReasoningService(
                runMapper, reasoningMapper, sessionMapper, eventPublisher, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static RunEntity runningMainRun() {
        RunEntity r = new RunEntity();
        r.setId("run_1");
        r.setSessionId("sess_1");
        r.setDepth(0);
        r.setStatus(RunStatus.RUNNING);
        r.setWorkerId("wrk_1");
        r.setExecutionEpoch(2L);
        r.setLeaseExpiresAt(NOW.plusSeconds(30));
        return r;
    }

    @Test
    void saveRound_checksLeaseAndPublishesEventOnInsert() {
        when(runMapper.selectByIdForUpdate("run_missing")).thenReturn(null);
        assertThat(service.saveRound("run_missing", "wrk_1", 2L, 1, "thinking")).isFalse();

        RunEntity subRun = runningMainRun();
        subRun.setDepth(1);
        when(runMapper.selectByIdForUpdate("run_sub")).thenReturn(subRun);
        assertThat(service.saveRound("run_sub", "wrk_1", 2L, 1, "thinking")).isFalse();

        RunEntity expired = runningMainRun();
        expired.setLeaseExpiresAt(NOW.minusSeconds(1));
        when(runMapper.selectByIdForUpdate("run_exp")).thenReturn(expired);
        assertThat(service.saveRound("run_exp", "wrk_1", 2L, 1, "thinking")).isFalse();

        RunEntity valid = runningMainRun();
        when(runMapper.selectByIdForUpdate("run_1")).thenReturn(valid);
        when(reasoningMapper.insert("run_1", 1, "thought 1")).thenReturn(1);
        assertThat(service.saveRound("run_1", "wrk_1", 2L, 1, "thought 1")).isTrue();
        verify(eventPublisher).publish("run_1", "sess_1", RunEventType.RUN_REASONING_ROUND_SAVED, Map.of("round_no", 1));

        when(reasoningMapper.insert("run_1", 2, "dup")).thenReturn(0);
        assertThat(service.saveRound("run_1", "wrk_1", 2L, 2, "dup")).isTrue();
        verify(eventPublisher, never()).publish(eq("run_1"), eq("sess_1"), eq(RunEventType.RUN_REASONING_ROUND_SAVED), eq(Map.of("round_no", 2)));
    }

    @Test
    void listRounds_validatesQueryAuthorizationAndPagination() {
        assertThatThrownBy(() -> service.listRounds("sess_1", "u1", "run_1", -1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_reasoning_query_invalid");
        assertThatThrownBy(() -> service.listRounds("sess_1", "u1", "run_1", 0, 21))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_reasoning_query_invalid");

        when(runMapper.selectByIdSessionOwner("run_1", "sess_1", "u1")).thenReturn(null);
        assertThatThrownBy(() -> service.listRounds("sess_1", "u1", "run_1", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("run_not_found");

        RunEntity run = runningMainRun();
        SessionEntity session = new SessionEntity();
        session.setId("sess_1");
        session.setOwnerId("u1");
        when(runMapper.selectByIdSessionOwner("run_1", "sess_1", "u1")).thenReturn(run);
        when(sessionMapper.selectById("sess_1")).thenReturn(session);
        when(reasoningMapper.listPage("run_1", 0, 10))
                .thenReturn(List.of(new RoundRow(1, "Step 1", true)));

        ReasoningPage page = service.listRounds("sess_1", "u1", "run_1", 0, 10);
        assertThat(page.items()).hasSize(1);
        assertThat(page.nextAfterRound()).isEqualTo(1);
    }
}
