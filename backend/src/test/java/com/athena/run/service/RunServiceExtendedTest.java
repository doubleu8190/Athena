package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RunServiceExtendedTest {

    @Test
    void listRuns_listEvents_andListToolCalls() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_ext_list",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);

                    assertThatThrownBy(() -> ctx.runService().listRuns("ses_1", "usr_1", null, 0))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_limit_invalid");

                    assertThatThrownBy(() -> ctx.runService().listRuns("ses_1", "usr_1", null, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_not_found");

                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.FAILED,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_2",
                            "ses_1",
                            "usr_1",
                            RunStatus.FAILED,
                            now.plusSeconds(10));

                    RunListResponse runs = ctx.runService().listRuns("ses_1", "usr_1", null, 1);
                    assertThat(runs.items()).hasSize(1);
                    assertThat(runs.nextCursor()).isNotBlank();

                    // listEvents
                    assertThatThrownBy(
                                    () -> ctx.runService().listEvents("ses_1", "usr_1", "run_1", -1, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_events_query_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.runService()
                                                    .listEvents("ses_1", "usr_1", "run_missing", 0, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_not_found");

                    ctx.eventPublisher().publish("run_1", "ses_1", RunEventType.RUN_QUEUED, Map.of());
                    ctx.eventPublisher().publish("run_1", "ses_1", RunEventType.RUN_FAILED, Map.of());

                    RunEventListResponse evResp =
                            ctx.runService().listEvents("ses_1", "usr_1", "run_1", 0L, 1);
                    assertThat(evResp.items()).hasSize(1);
                    assertThat(evResp.nextAfterSequence()).isEqualTo(1L);

                    // listToolCalls
                    assertThatThrownBy(
                                    () ->
                                            ctx.runService()
                                                    .listToolCalls("ses_1", "usr_1", "run_1", -1, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_tool_calls_query_invalid");

                    for (int i = 1; i <= 2; i++) {
                        RunIntegrationTestSupport.seedToolCall(
                                ctx.jdbc(),
                                "tc_" + i,
                                "run_1",
                                "ses_1",
                                "call_" + i,
                                i,
                                0L,
                                "builtin_search",
                                ToolKind.BUILTIN.value(),
                                "search",
                                RunToolCallStatus.COMPLETED.value(),
                                null,
                                null,
                                null,
                                null,
                                now);
                    }

                    RunToolCallListResponse tcResp =
                            ctx.runService().listToolCalls("ses_1", "usr_1", "run_1", 0L, 1);
                    assertThat(tcResp.items()).hasSize(1);
                    assertThat(tcResp.nextAfterOrdinal()).isEqualTo(1L);
                });
    }

    @Test
    void retryRun_coversValidationConflictsAndSuccess() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_ext_retry",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    assertThatThrownBy(
                                    () ->
                                            ctx.runService()
                                                    .retryRun(
                                                            "ses_1",
                                                            "usr_1",
                                                            "run_1",
                                                            admin.sessionId(),
                                                            new RunRetryRequest(" ", false)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_input_invalid");

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.FAILED,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_2",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now.plusSeconds(10));
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ?,"
                                            + " main_prompt_version_id = 'sysprompt_main_initial'"
                                            + " WHERE id IN ('run_1','run_2')",
                                    prof.id());

                    // 非最新 Run -> 409 run_not_latest
                    assertThatThrownBy(
                                    () ->
                                            ctx.runService()
                                                    .retryRun(
                                                            "ses_1",
                                                            "usr_1",
                                                            "run_1",
                                                            admin.sessionId(),
                                                            new RunRetryRequest("req_1", false)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_not_latest")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);

                    // 最新 Run 状态为 completed -> run_not_failed
                    assertThatThrownBy(
                                    () ->
                                            ctx.runService()
                                                    .retryRun(
                                                            "ses_1",
                                                            "usr_1",
                                                            "run_2",
                                                            admin.sessionId(),
                                                            new RunRetryRequest("req_1", false)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_not_failed");

                    // 改为 failed 且存在 unknown 工具调用 -> 需要 confirmUnknown=true
                    ctx.jdbc().update("UPDATE runs SET status = 'failed' WHERE id = 'run_2'");
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "tc_unk",
                            "run_2",
                            "ses_1",
                            "call_unk",
                            1L,
                            0L,
                            "builtin_x",
                            ToolKind.BUILTIN.value(),
                            "x",
                            RunToolCallStatus.UNKNOWN.value(),
                            null,
                            null,
                            null,
                            null,
                            now);

                    assertThatThrownBy(
                                    () ->
                                            ctx.runService()
                                                    .retryRun(
                                                            "ses_1",
                                                            "usr_1",
                                                            "run_2",
                                                            admin.sessionId(),
                                                            new RunRetryRequest("req_1", false)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("tool_retry_confirmation_required");

                    // confirmUnknown=true -> 重试成功入队
                    RunResponse retried =
                            ctx.runService()
                                    .retryRun(
                                            "ses_1",
                                            "usr_1",
                                            "run_2",
                                            admin.sessionId(),
                                            new RunRetryRequest("req_2", true));
                    assertThat(retried.status()).isEqualTo(RunModels.STATUS_QUEUED);
                    assertThat(retried.retryOfRunId()).isEqualTo("run_2");
                    assertThat(
                                    ctx.runEventMapper()
                                            .listAfterSequence(retried.id(), "ses_1", 0L, 10))
                            .anyMatch(e -> e.getType() == RunEventType.RUN_QUEUED);
                });
    }
}
