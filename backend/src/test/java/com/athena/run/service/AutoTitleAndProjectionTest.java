package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.security.enums.UserRole;
import com.athena.session.entity.SessionEntity;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AutoTitleAndProjectionTest {

    @Test
    void autoTitleService_fallbackAndAsyncSchedule() throws Exception {
        assertThat(AutoTitleService.fallbackTitleFromMessage(null)).isEmpty();
        assertThat(AutoTitleService.fallbackTitleFromMessage("  ")).isEmpty();
        assertThat(AutoTitleService.fallbackTitleFromMessage("Hello\n\tworld\u0000!"))
                .isEqualTo("Hello world!");
        assertThat(AutoTitleService.fallbackTitleFromMessage("一".repeat(30)))
                .hasSize(AutoTitleService.AUTO_TITLE_FALLBACK_MAX_CHARS);

        RunIntegrationTestSupport.withIsolatedPg(
                "run_autotitle_async",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "s1", "u1", null, now);

                    // 空白输入直接忽略，不写入标题
                    ctx.autoTitleService().scheduleAutoTitleIfEmpty("u1", "s1", "p_missing", "  ");
                    assertThat(ctx.sessionMapper().selectById("s1").getTitle()).isNull();

                    // 模型配置不存在时，异步任务降级为从用户消息截取的 fallback 标题
                    ctx.autoTitleService()
                            .scheduleAutoTitleIfEmpty("u1", "s1", "p_missing", "帮我分析季度财报");

                    long deadline = System.currentTimeMillis() + 5_000L;
                    SessionEntity saved = null;
                    while (System.currentTimeMillis() < deadline) {
                        saved = ctx.sessionMapper().selectById("s1");
                        if (saved != null && saved.getTitle() != null) {
                            break;
                        }
                        Thread.sleep(50L);
                    }
                    assertThat(saved).isNotNull();
                    assertThat(saved.getTitle()).isEqualTo("帮我分析季度财报");
                });
    }

    @Test
    void subagentProjectionService_projectsInputInteractions() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_subagent_proj",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "s1", "u1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_empty",
                            "s1",
                            "u1",
                            RunStatus.COMPLETED,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "s1",
                            "u1",
                            RunStatus.RUNNING,
                            now);

                    assertThat(ctx.subagentProjectionService().projectInputInteractions(null))
                            .isEmpty();
                    assertThat(ctx.subagentProjectionService().projectInputInteractions("run_empty"))
                            .isEmpty();

                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES (?, 's1', 'run_1', 10, 'assistant',"
                                            + " 'completed', 'turn_q',"
                                            + " '[{\"type\":\"text\",\"text\":\"Which region?\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    "msg_q",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES (?, 's1', 'run_1', 11, 'user', 'completed',"
                                            + " 'turn_a',"
                                            + " '[{\"type\":\"text\",\"text\":\"APAC\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    "msg_a",
                                    Timestamp.from(now.plusSeconds(60)));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO run_input_requests (id, run_id, session_id,"
                                            + " status, question_message_id, answer_message_id,"
                                            + " created_at, answered_at)"
                                            + " VALUES ('req_1', 'run_1', 's1', 'answered',"
                                            + " 'msg_q', 'msg_a', ?, ?)",
                                    Timestamp.from(now),
                                    Timestamp.from(now.plusSeconds(60)));

                    List<RunInputInteractionResponse> interactions =
                            ctx.subagentProjectionService().projectInputInteractions("run_1");
                    assertThat(interactions).hasSize(1);
                    assertThat(interactions.get(0).questionText()).isEqualTo("Which region?");
                    assertThat(interactions.get(0).answerText()).isEqualTo("APAC");
                });
    }
}
