package com.athena.tool.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.ToolEffectReconciliationProperties;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.tool.pipeline.CircuitBreakerState;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.service.ToolEffectReconciliationService;
import com.athena.web.GlobalExceptionHandler;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

class ToolEffectReconciliationControllerIntegrationTest {

    private static AuthContext authContext(String userId) {
        Instant now = Instant.now();
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@athena.test",
                        userId,
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "sess_" + userId);
    }

    private static String seedPendingEntry(
            GraphPostgresTestSupport.GraphTestContext ctx, String ownerId, String suffix) {
        ctx.seedUser(ownerId);
        String graphVersionId = "gv_ctrl_reconcile_" + suffix;
        CompiledGraph graph =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("out", String.class, ""))
                        .addNode("noop", (state, nodeCtx) -> StateUpdate.of(Map.of("out", "ok")))
                        .entryPoint("noop")
                        .addEdge("noop", GraphConstants.END)
                        .compile(graphVersionId);
        ctx.seedGraphVersion(graph, ownerId);
        var seed = ctx.seedThreadAndBranch(ownerId, graphVersionId);
        GraphRunEntity run =
                ctx.enqueueRun(
                        seed.threadId(),
                        seed.branchId(),
                        graphVersionId,
                        GraphRunTriggerType.USER_MESSAGE,
                        null,
                        Map.of(),
                        3);
        ctx.jdbc()
                .update(
                        "UPDATE graph_runs SET owner_id = ?, status = 'FAILED',"
                                + " error_code = 'graph_execution_error' WHERE id = ?",
                        ownerId,
                        run.getId());
        NodeContext nodeCtx =
                NodeContexts.minimal(
                        run.getThreadId(),
                        run.getId(),
                        "",
                        "ckpt_1",
                        "task_1",
                        0,
                        Map.of(),
                        () -> false);
        ToolEffectLedgerSupport ledger =
                new ToolEffectLedgerSupport(ctx.toolEffectLedgerMapper(), ctx.artifactStore());
        try {
            ledger.executeWithLedger(
                    new ToolInvocation(
                            "pay_tool",
                            "pay_tool",
                            "tc_1",
                            "mcp",
                            0,
                            "srv_1",
                            Set.of(),
                            "write",
                            false,
                            false,
                            Map.of(),
                            Map.of("amount", 10),
                            Map.of("amount", 10),
                            Map.of(),
                            Set.of(),
                            true,
                            false,
                            ownerId,
                            null,
                            null,
                            nodeCtx,
                            0,
                            CircuitBreakerState.empty()),
                    ignored -> {
                        throw new IllegalStateException("drop");
                    });
        } catch (IllegalStateException ignored) {
            // expected to leave IN_FLIGHT entry
        }
        return ToolEffectLedgerSupport.idempotencyKey(nodeCtx, 0);
    }

    @Test
    void listAndResolveEndpointsEnforceAuthHeadersAndStatusMappings() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "tool_effect_reconcile_ctrl",
                ctx -> {
                    String key = seedPendingEntry(ctx, "u1", "ctrl1");
                    ctx.seedUser("u2");
                    ToolEffectReconciliationService service =
                            new ToolEffectReconciliationService(
                                    ctx.toolEffectLedgerMapper(),
                                    ctx.artifactStore(),
                                    new ToolEffectReconciliationProperties(
                                            true, 5L, 5L, "人工对账确认外部副作用已完成。"),
                                    Clock.systemUTC());
                    service.reconcileTerminalRuns();
                    ToolEffectReconciliationController controller =
                            new ToolEffectReconciliationController(service);
                    MockMvc mvc =
                            MockMvcBuilders.standaloneSetup(controller)
                                    .setControllerAdvice(new GlobalExceptionHandler())
                                    .setMessageConverters(
                                            new MappingJackson2HttpMessageConverter(
                                                    JacksonConfig.sharedJsonMapper()
                                                            .copy()
                                                            .setPropertyNamingStrategy(
                                                                    PropertyNamingStrategies
                                                                            .SNAKE_CASE)))
                                    .build();

                    // 401 without auth context
                    mvc.perform(get("/api/v1/tool-effect-reconciliations"))
                            .andExpect(status().isUnauthorized());

                    // 200 list pending with Cache-Control: no-store
                    mvc.perform(
                                    get("/api/v1/tool-effect-reconciliations")
                                            .param("limit", "10")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    authContext("u1")))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.items[0].idempotency_key").value(key));

                    // 404 when resolved by non-owner
                    mvc.perform(
                                    post("/api/v1/tool-effect-reconciliations/{k}/resolve", key)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    authContext("u2"))
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"action\":\"CONFIRMED\"}"))
                            .andExpect(status().isNotFound());

                    // 422 when action invalid
                    mvc.perform(
                                    post("/api/v1/tool-effect-reconciliations/{k}/resolve", key)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    authContext("u1"))
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"action\":\"SYSTEM\"}"))
                            .andExpect(status().isUnprocessableEntity());

                    // 200 resolve confirmed
                    mvc.perform(
                                    post("/api/v1/tool-effect-reconciliations/{k}/resolve", key)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    authContext("u1"))
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"action\":\"CONFIRMED\",\"note\":\"ok\"}"))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.status").value("COMMITTED"))
                            .andExpect(jsonPath("$.reconciliation_action").value("CONFIRMED"));

                    // 409 repeat resolve
                    mvc.perform(
                                    post("/api/v1/tool-effect-reconciliations/{k}/resolve", key)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    authContext("u1"))
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"action\":\"ABORTED\"}"))
                            .andExpect(status().isConflict());
                });
    }
}
