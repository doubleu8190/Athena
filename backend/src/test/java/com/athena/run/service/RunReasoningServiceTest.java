package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.service.RunReasoningService.ReasoningPage;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RunReasoningServiceTest {

    @Test
    void saveRound_checksLeaseAndPublishesEventOnInsert() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_reason_save",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "sess_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "sess_2", "usr_1", null, now);

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "sess_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_1",
                            2L,
                            now.plusSeconds(30),
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sub",
                            "sess_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            1,
                            "run_1",
                            "wrk_1",
                            2L,
                            now.plusSeconds(30),
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_exp",
                            "sess_2",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_1",
                            2L,
                            now.minusSeconds(1),
                            now);

                    assertThat(
                                    ctx.reasoningService()
                                            .saveRound("run_missing", "wrk_1", 2L, 1, "thinking"))
                            .isFalse();
                    assertThat(
                                    ctx.reasoningService()
                                            .saveRound("run_exp", "wrk_1", 2L, 1, "thinking"))
                            .isFalse();

                    // 子 Run 持有有效租约时也允许持久化并查询思考轮次
                    assertThat(
                                    ctx.reasoningService()
                                            .saveRound("run_sub", "wrk_1", 2L, 1, "sub thinking"))
                            .isTrue();
                    ReasoningPage subPage =
                            ctx.reasoningService().listRounds("sess_1", "usr_1", "run_sub", 0, 10);
                    assertThat(subPage.items()).hasSize(1);
                    assertThat(subPage.items().get(0).text()).isEqualTo("sub thinking");

                    assertThat(
                                    ctx.reasoningService()
                                            .saveRound("run_1", "wrk_1", 2L, 1, "thought 1"))
                            .isTrue();
                    List<RunEventEntity> eventsAfterFirst =
                            ctx.runEventMapper().listAfterSequence("run_1", "sess_1", 0L, 10);
                    assertThat(eventsAfterFirst).hasSize(1);
                    assertThat(eventsAfterFirst.get(0).getType())
                            .isEqualTo(RunEventType.RUN_REASONING_ROUND_SAVED);
                    assertThat(eventsAfterFirst.get(0).getPayload().get("round_no")).isEqualTo(1);

                    // 同一 round_no 重复写入幂等忽略，不再新增事件
                    assertThat(ctx.reasoningService().saveRound("run_1", "wrk_1", 2L, 1, "dup"))
                            .isTrue();
                    List<RunEventEntity> eventsAfterDup =
                            ctx.runEventMapper().listAfterSequence("run_1", "sess_1", 0L, 10);
                    assertThat(eventsAfterDup).hasSize(1);
                });
    }

    @Test
    void listRounds_validatesQueryAuthorizationAndPagination() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_reason_list",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u2", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "sess_1", "u1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "sess_1",
                            "u1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_1",
                            2L,
                            now.plusSeconds(30),
                            now);

                    assertThatThrownBy(
                                    () ->
                                            ctx.reasoningService()
                                                    .listRounds("sess_1", "u1", "run_1", -1, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_reasoning_query_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.reasoningService()
                                                    .listRounds("sess_1", "u1", "run_1", 0, 21))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_reasoning_query_invalid");

                    assertThatThrownBy(
                                    () ->
                                            ctx.reasoningService()
                                                    .listRounds("sess_1", "u2", "run_1", 0, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("run_not_found");

                    ctx.reasoningService().saveRound("run_1", "wrk_1", 2L, 1, "Step 1");
                    ctx.reasoningService().saveRound("run_1", "wrk_1", 2L, 2, "Step 2");

                    ReasoningPage page1 =
                            ctx.reasoningService().listRounds("sess_1", "u1", "run_1", 0, 1);
                    assertThat(page1.items()).hasSize(1);
                    assertThat(page1.items().get(0).roundNo()).isEqualTo(1);
                    assertThat(page1.items().get(0).text()).isEqualTo("Step 1");
                    assertThat(page1.nextAfterRound()).isEqualTo(1);

                    ReasoningPage page2 =
                            ctx.reasoningService().listRounds("sess_1", "u1", "run_1", 1, 10);
                    assertThat(page2.items()).hasSize(1);
                    assertThat(page2.items().get(0).roundNo()).isEqualTo(2);
                    assertThat(page2.nextAfterRound()).isNull();
                });
    }
}
