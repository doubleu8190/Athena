package com.athena.run.controller;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunModelSnapshotResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.run.model.RunModels.RunUsageResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.athena.run.service.RunService;
import com.athena.run.service.RunReasoningService;
import com.athena.run.service.RunReasoningService.ReasoningPage;
import com.athena.run.service.RunReasoningService.ReasoningRound;
import com.athena.run.service.RunStreamService;

class RunControllerTest {

    private RunService runService;
    private RunStreamService runStreamService;
    private RunReasoningService reasoningService;
    private MockMvc mvc;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        runService = mock(RunService.class);
        runStreamService = mock(RunStreamService.class);
        reasoningService = mock(RunReasoningService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        RunController controller = new RunController(runService, runStreamService, reasoningService);
        mvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                        .build();
    }

    private AuthContext userCtx() {
        return new AuthContext(
                new AuthUser(
                        "usr_1",
                        "u1@corp.com",
                        "User1",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_auth_1");
    }

    private RunResponse sampleRun(RunStatus statusValue) {
        return new RunResponse(
                "run_1",
                "ses_1",
                statusValue,
                "msg_1",
                1L,
                null,
                "llmprof_1",
                new RunModelSnapshotResponse("llmprof_1", "GPT-4o", "gpt-4o", "通用", true, 1),
                1L,
                1L,
                now,
                now,
                null,
                now,
                now,
                null,
                null,
                null,
                null,
                new RunUsageResponse(null, null, null, false, List.of(), null, null),
                null,
                List.of(),
                null,
                null,
                List.of(),
                null,
                "run_1",
                null,
                0,
                null,
                null,
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                null,
                false);
    }

    @Test
    void listReasoningUsesAuthenticatedOwnerAndRoundCursor() throws Exception {
        when(reasoningService.listRounds("ses_1", "usr_1", "run_1", 1, 2))
                .thenReturn(new ReasoningPage(List.of(new ReasoningRound(3, "检查工具结果")), 3));

        mvc.perform(get("/api/v1/sessions/ses_1/runs/run_1/reasoning")
                        .param("after_round", "1")
                        .param("limit", "2")
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, userCtx()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].round_no").value(3))
                .andExpect(jsonPath("$.items[0].text").value("检查工具结果"))
                .andExpect(jsonPath("$.next_after_round").value(3));
    }

    @Test
    void allElevenRunEndpointsMatchContract() throws Exception {
        AuthContext ctx = userCtx();
        RunResponse queued = sampleRun(RunStatus.QUEUED);

        // 1. POST /api/v1/sessions/{session_id}/runs
        when(runService.createRun(eq("ses_1"), eq("usr_1"), eq("ses_auth_1"), any()))
                .thenReturn(queued);
        mvc.perform(
                        post("/api/v1/sessions/ses_1/runs")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"request_id\":\"req_1\",\"text\":\"你好\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/sessions/ses_1/runs/run_1"))
                .andExpect(jsonPath("$.id").value("run_1"))
                .andExpect(jsonPath("$.status").value("queued"));

        // 2. GET /api/v1/sessions/{session_id}/runs
        when(runService.listRuns("ses_1", "usr_1", null, 20))
                .thenReturn(new RunListResponse(List.of(queued), null));
        mvc.perform(
                        get("/api/v1/sessions/ses_1/runs")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value("run_1"));

        // 3. GET /api/v1/sessions/{session_id}/runs/{run_id}
        when(runService.getRun("ses_1", "usr_1", "run_1")).thenReturn(queued);
        mvc.perform(
                        get("/api/v1/sessions/ses_1/runs/run_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("run_1"));

        // 4. POST /api/v1/sessions/{session_id}/runs/{run_id}/cancel
        when(runService.cancelRun("ses_1", "usr_1", "run_1")).thenReturn(sampleRun(RunStatus.CANCELLED));
        mvc.perform(
                        post("/api/v1/sessions/ses_1/runs/run_1/cancel")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("cancelled"));

        // 5. POST /api/v1/sessions/{session_id}/runs/{run_id}/retry
        when(runService.retryRun(eq("ses_1"), eq("usr_1"), eq("run_1"), eq("ses_auth_1"), any()))
                .thenReturn(queued);
        mvc.perform(
                        post("/api/v1/sessions/ses_1/runs/run_1/retry")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"request_id\":\"req_retry_1\"}")
                                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("run_1"));

        // 6. POST /api/v1/sessions/{session_id}/runs/{run_id}/input-requests/{input_request_id}/answer
        when(runService.answerInputRequest(
                        eq("ses_1"), eq("usr_1"), eq("run_1"), eq("ireq_1"), any()))
                .thenReturn(queued);
        mvc.perform(
                        post("/api/v1/sessions/ses_1/runs/run_1/input-requests/ireq_1/answer")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"request_id\":\"req_ans_1\",\"text\":\"补充说明\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("queued"));

        // 7. GET /api/v1/sessions/{session_id}/runs/{run_id}/events
        when(runService.listEvents("ses_1", "usr_1", "run_1", 0L, 50))
                .thenReturn(
                        new RunEventListResponse(
                                List.of(
                                        new RunEventResponse(
                                                "evt_1",
                                                "run_1",
                                                1L,
                                                RunEventType.RUN_QUEUED,
                                                now,
                                                Map.of("status", "queued"))),
                                null));
        mvc.perform(
                        get("/api/v1/sessions/ses_1/runs/run_1/events")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].type").value("run_queued"));

        // 8. GET /api/v1/sessions/{session_id}/runs/{run_id}/tool-calls
        when(runService.listToolCalls("ses_1", "usr_1", "run_1", 0L, 50))
                .thenReturn(
                        new RunToolCallListResponse(
                                List.of(
                                        new RunToolCallSummaryResponse(
                                                "rtc_1",
                                                "call_1",
                                                1L,
                                                1,
                                                null,
                                                ToolKind.BUILTIN,
                                                "search",
                                                "search",
                                                RunToolCallStatus.COMPLETED,
                                                now,
                                                now,
                                                10L,
                                                null,
                                                false)),
                                null));
        mvc.perform(
                        get("/api/v1/sessions/ses_1/runs/run_1/tool-calls")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].protocol_tool_call_id").value("call_1"))
                .andExpect(jsonPath("$.items[0].round_no").value(1));

        // 9. GET /api/v1/sessions/{session_id}/runs/{run_id}/tool-calls/{call_id}
        when(runService.getToolCall("ses_1", "usr_1", "run_1", "call_1"))
                .thenReturn(
                        new RunToolCallDetailResponse(
                                "rtc_1",
                                "call_1",
                                1L,
                                1,
                                null,
                                ToolKind.BUILTIN,
                                "search",
                                "search",
                                RunToolCallStatus.COMPLETED,
                                now,
                                now,
                                10L,
                                null,
                                false,
                                null,
                                List.of(),
                                0,
                                Map.of("status", "completed"),
                                List.of(),
                                null,
                                null));
        mvc.perform(
                        get("/api/v1/sessions/ses_1/runs/run_1/tool-calls/call_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.protocol_tool_call_id").value("call_1"))
                .andExpect(jsonPath("$.round_no").value(1));

        // 10. POST /api/v1/sessions/{session_id}/runs/{run_id}/tool-calls/{call_id}/approval
        when(runService.approveOrRejectToolCall(
                        eq("ses_1"), eq("usr_1"), eq("run_1"), eq("call_1"), any()))
                .thenReturn(queued);
        mvc.perform(
                        post("/api/v1/sessions/ses_1/runs/run_1/tool-calls/call_1/approval")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"request_id\":\"req_app_1\",\"decision\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("queued"));

        // 11. GET /api/v1/sessions/{session_id}/runs/{run_id}/stream
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(runStreamService.streamRun("ses_1", "usr_1", "run_1", "v1:inst_1:100-0"))
                .thenReturn(emitter);
        mvc.perform(
                        get("/api/v1/sessions/ses_1/runs/run_1/stream")
                                .header("Last-Event-ID", "v1:inst_1:100-0")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Accel-Buffering", "no"));
    }
}
