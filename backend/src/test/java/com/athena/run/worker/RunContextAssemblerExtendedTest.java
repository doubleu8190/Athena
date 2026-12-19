package com.athena.run.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RunContextAssemblerExtendedTest {

    @Test
    void mainPromptOmitsSkillCatalog_compressionAndToolArgsResolution() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_asm_ext",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    RuntimeModelProfile runtime =
                            ctx.modelProfileService().resolveRuntimeCredentials(prof.id());
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);

                    // 1. 技能目录渲染（本次已选 + 其他可用技能）
                    SessionEntity session = ctx.sessionMapper().selectById("ses_1");
                    RunEntity run = ctx.runMapper().selectById("run_1");
                    run.setMainPromptVersionId("sysprompt_main_v2");
                    run.setContextCutoffSequence(10L);
                    run.setSkillSnapshot(
                            new RunSkillSnapshot(
                                    1,
                                    List.of("sk_1"),
                                    List.of(
                                            new SkillSnapshotItem(
                                                    "sk_1",
                                                    "payroll-check",
                                                    "发薪检查",
                                                    "检查发薪异常",
                                                    null,
                                                    null,
                                                    null,
                                                    null),
                                            new SkillSnapshotItem(
                                                    "sk_2",
                                                    "tax-helper",
                                                    "税务助手",
                                                    "个税计算",
                                                    null,
                                                    null,
                                                    null,
                                                    null))));
                    String prompt = ctx.contextAssembler().buildSystemPrompt(run, session);
                    assertThat(prompt)
                            .contains("dispatch_subagents")
                            .doesNotContain("发薪检查")
                            .doesNotContain("税务助手")
                            .doesNotContain("可用企业技能");

                    // 2. 触发上下文压缩并持久化到 session_context_ledgers 与 session_context_episodes
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO llm_compression_policy_versions (id,"
                                            + " compression_model_profile_id, trigger_tokens,"
                                            + " trigger_ratio, recent_ratio, recent_token_cap,"
                                            + " summary_ratio, summary_token_cap, created_at)"
                                            + " VALUES ('cmpol_1', ?, 10, 0.75, 0.25, 10,"
                                            + " 0.15, 500, ?)",
                                    prof.id(),
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('m_2', 'ses_1', 'run_1', 2, 'assistant',"
                                            + " 'completed', 'turn_2',"
                                            + " '[{\"type\":\"text\",\"text\":\"这是一段足够长的第一轮助手回答文本用于触发压缩\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('m_3', 'ses_1', 'run_1', 3, 'user',"
                                            + " 'completed', 'turn_3',"
                                            + " '[{\"type\":\"text\",\"text\":\"这是一段足够长的第二轮用户追问文本用于触发压缩\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now));

                    ctx.openAiServer()
                            .enqueueEpisodeJson(
                                    "{\"summary\":\"完成第一轮问答\",\"facts\":[{\"fact\":\"已完成第一轮助手回答\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"seq:2\",\"verbatim_spans\":[\"第一轮助手回答\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"seq:2\"]}");
                    run.setCompressionPolicyVersionId("cmpol_1");
                    List<ChatMessage> msgs =
                            ctx.contextAssembler()
                                    .buildContextMessagesWithCompression(
                                            run, runtime, session, prompt);
                    assertThat(msgs).isNotEmpty();
                    assertThat(ctx.sessionContextLedgerMapper().selectLatestBySessionId("ses_1"))
                            .isNotNull();
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT COUNT(*) FROM session_context_episodes"
                                                            + " WHERE session_id = 'ses_1'"
                                                            + " AND folded_into_episode_id IS NULL",
                                                    Integer.class))
                            .isGreaterThan(0);

                    // 3. resolveCallArgumentsJson
                    String partsJson =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "call_1",
                                                                            "fn",
                                                                            "{\"k\":1}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "em_1",
                            "ses_1",
                            "run_1",
                            1L,
                            "assistant",
                            partsJson,
                            now);
                    RunToolCallEntity tc = new RunToolCallEntity();
                    tc.setCallMessageId("em_1");
                    tc.setProtocolToolCallId("call_1");
                    assertThat(ctx.contextAssembler().resolveCallArgumentsJson(tc))
                            .isEqualTo("{\"k\":1}");
                    assertThat(ctx.contextAssembler().resolveCallArgumentsJson(null))
                            .isEqualTo("{}");
                });
    }
}
