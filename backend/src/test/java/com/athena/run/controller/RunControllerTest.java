package com.athena.run.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RunControllerTest {

    private static MockMvc buildMvc(RunIntegrationTestSupport.RunContext ctx) {
        RunController controller =
                new RunController(ctx.runService(), ctx.runStreamService(), ctx.reasoningService());
        ObjectMapper mapper = JacksonConfig.sharedSnakeCaseMapper();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @Test
    void listReasoningUsesAuthenticatedOwnerAndRoundCursor() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_ctrl_reason",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext auth =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    ctx.reasoningService().saveRound("run_1", "wrk_1", 1L, 1, "轮次1");
                    ctx.reasoningService().saveRound("run_1", "wrk_1", 1L, 3, "检查工具结果");
                    ctx.reasoningService().saveRound("run_1", "wrk_1", 1L, 4, "总结输出");

                    MockMvc mvc = buildMvc(ctx);
                    mvc.perform(
                                    get("/api/v1/sessions/ses_1/runs/run_1/reasoning")
                                            .param("after_round", "1")
                                            .param("limit", "1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].round_no").value(3))
                            .andExpect(jsonPath("$.items[0].text").value("检查工具结果"))
                            .andExpect(jsonPath("$.next_after_round").value(3));
                });
    }

    @Test
    void allElevenRunEndpointsMatchContract() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_ctrl_all",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext auth =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    RunIntegrationTestSupport.seedDefaultModelProfile(ctx, auth, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    MockMvc mvc = buildMvc(ctx);

                    // 1. POST /api/v1/sessions/{session_id}/runs
                    MvcResult createdRes =
                            mvc.perform(
                                            post("/api/v1/sessions/ses_1/runs")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"request_id\":\"req_1\",\"text\":\"你好\"}"))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.status").value("queued"))
                                    .andReturn();
                    JsonNode createdJson =
                            ctx.objectMapper()
                                    .readTree(createdRes.getResponse().getContentAsString());
                    String runId = createdJson.get("id").asText();

                    // 2. GET /api/v1/sessions/{session_id}/runs
                    mvc.perform(
                                    get("/api/v1/sessions/ses_1/runs")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].id").value(runId));

                    // 3. GET /api/v1/sessions/{session_id}/runs/{run_id}
                    mvc.perform(
                                    get("/api/v1/sessions/ses_1/runs/" + runId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(runId));

                    // 4. GET /api/v1/sessions/{session_id}/runs/{run_id}/events
                    mvc.perform(
                                    get("/api/v1/sessions/ses_1/runs/" + runId + "/events")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].type").value("run_queued"));

                    // 5. POST /api/v1/sessions/{session_id}/runs/{run_id}/cancel
                    mvc.perform(
                                    post("/api/v1/sessions/ses_1/runs/" + runId + "/cancel")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.status").value("cancelled"));

                    // 6. POST /api/v1/sessions/{session_id}/runs/{run_id}/retry（仅失败终态主 Run 可重试）
                    ctx.jdbc().update("UPDATE runs SET status = 'failed' WHERE id = ?", runId);
                    MvcResult retryRes =
                            mvc.perform(
                                            post("/api/v1/sessions/ses_1/runs/" + runId + "/retry")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content("{\"request_id\":\"req_retry_1\"}"))
                                    .andExpect(status().isOk())
                                    .andExpect(jsonPath("$.status").value("queued"))
                                    .andReturn();
                    String retriedRunId =
                            ctx.objectMapper()
                                    .readTree(retryRes.getResponse().getContentAsString())
                                    .get("id")
                                    .asText();

                    // 7. POST interactions/submit（用户输入单批次）
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'waiting_for_user_action' WHERE id = ?",
                                    retriedRunId);
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('cmsg_q_1', 'ses_1', ?, 99, 'assistant',"
                                            + " 'completed', 'turn_q_1',"
                                            + " '[{\"type\":\"text\",\"text\":\"请补充信息\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    retriedRunId,
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO run_input_requests (id, run_id, session_id,"
                                            + " status, question_message_id, created_at)"
                                            + " VALUES ('ireq_1', ?, 'ses_1', 'pending',"
                                            + " 'cmsg_q_1', ?)",
                                    retriedRunId,
                                    Timestamp.from(now));
                    mvc.perform(
                                    post("/api/v1/sessions/ses_1/runs/"
                                                    + retriedRunId
                                                    + "/interactions/submit")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"request_id\":\"req_ans_1\",\"approvals\":[],"
                                                            + "\"inputs\":[{\"input_request_id\":\"ireq_1\",\"text\":\"补充说明\"}]}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.status").value("queued"));

                    // 8 & 9 & 10. tool-calls 列表、详情与统一交互审批提交
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'waiting_for_user_action' WHERE id = ?",
                                    retriedRunId);
                    String tcParts =
                            RunIntegrationTestSupport.toPartsJson(
                                    List.of(
                                            MessagePart.toolCalls(
                                                    List.of(
                                                            OpenAiToolCall.function(
                                                                    "call_1",
                                                                    "search",
                                                                    "{\"q\":\"athena\"}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_ctrl_1",
                            "ses_1",
                            retriedRunId,
                            99L,
                            "assistant",
                            tcParts,
                            now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtc_1",
                            retriedRunId,
                            "ses_1",
                            "call_1",
                            1L,
                            0L,
                            "tool_search",
                            ToolKind.BUILTIN.value(),
                            "search",
                            RunToolCallStatus.PENDING_APPROVAL.value(),
                            "emsg_ctrl_1",
                            null,
                            null,
                            null,
                            now);

                    mvc.perform(
                                    get("/api/v1/sessions/ses_1/runs/"
                                                    + retriedRunId
                                                    + "/tool-calls")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].protocol_tool_call_id").value("call_1"))
                            .andExpect(jsonPath("$.items[0].round_no").value(1));

                    mvc.perform(
                                    get("/api/v1/sessions/ses_1/runs/"
                                                    + retriedRunId
                                                    + "/tool-calls/call_1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.protocol_tool_call_id").value("call_1"))
                            .andExpect(jsonPath("$.round_no").value(1));

                    mvc.perform(
                                    post("/api/v1/sessions/ses_1/runs/"
                                                    + retriedRunId
                                                    + "/interactions/submit")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"request_id\":\"req_app_1\","
                                                            + "\"approvals\":[{\"call_id\":\"call_1\",\"decision\":\"approve\"}],"
                                                            + "\"inputs\":[]}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.status").value("queued"));

                    // 11. GET /api/v1/sessions/{session_id}/runs/{run_id}/stream（对已取消的终态 run 建连）
                    MvcResult streamRes =
                            mvc.perform(
                                            get("/api/v1/sessions/ses_1/runs/" + runId + "/stream")
                                                    .header("Last-Event-ID", "v1:inst_1:100-0")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andReturn();
                    streamRes.getAsyncResult(5000L);
                    mvc.perform(asyncDispatch(streamRes))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Accel-Buffering", "no"));
                });
    }
}
