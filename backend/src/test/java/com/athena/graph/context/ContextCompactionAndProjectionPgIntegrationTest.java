package com.athena.conversation.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextCompactionAndProjectionPgIntegrationTest {

    @Test
    void compactsMicroAutoAndFallbackAndPreservesToolCallsProjection() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_ctx_compact",
                ctx -> {
                    ctx.seedUser("u1");
                    String bigToolOutput = "DATA_ROW_".repeat(120);
                    CompactionPolicy microPolicy = new CompactionPolicy(400, 0.25, 0.15, 256, 2);

                    CompiledGraph graph = new StateGraphBuilder()
                            .channel(CanonicalHistoryChannel.create())
                            .channel(LastValueChannel.of(
                                    ContextCompactionNode.WORKING_CONTEXT_CHANNEL,
                                    WorkingContextView.class,
                                    WorkingContextView.empty()))
                            .addNode(
                                    "seed",
                                    (s, c) -> StateUpdate.of(Map.of(
                                            CanonicalHistoryChannel.DEFAULT_NAME,
                                            List.of(
                                                    new CanonicalHistoryEntry(1, "user", "查询明细", null, null, null, Map.of()),
                                                    new CanonicalHistoryEntry(
                                                            2,
                                                            "assistant",
                                                            "",
                                                            null,
                                                            null,
                                                            null,
                                                            Map.of(
                                                                    "tool_calls",
                                                                    List.of(Map.of(
                                                                            "id", "tc_1",
                                                                            "name", "query_rows",
                                                                            "arguments", "{}")))),
                                                    new CanonicalHistoryEntry(3, "tool", bigToolOutput, "tc_1", "query_rows", null, Map.of()),
                                                    new CanonicalHistoryEntry(4, "user", "补充问题A", null, null, null, Map.of()),
                                                    new CanonicalHistoryEntry(5, "assistant", "最新回答B", null, null, null, Map.of())))))
                            .addNode(
                                    "compact",
                                    (s, c) -> new ContextCompactionNode(
                                            microPolicy,
                                            null,
                                            new ContextProjector(),
                                            c.artifactStore(),
                                            EpisodeSummarizer.DETERMINISTIC,
                                            "system prompt",
                                            "frozen ref")
                                            .execute(s, c))
                            .addEdge("seed", "compact")
                            .addEdge("compact", GraphConstants.END)
                            .entryPoint("seed")
                            .compile("gv_ctx_1");

                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of(),
                            3);
                    GraphRunEntity claimed = ctx.graphRunMapper().claimRunById(run.getId(), "wrk_1", 30, 60);
                    ctx.scheduler().executeClaimedRun(claimed);

                    GraphRunEntity done = ctx.graphRunMapper().selectById(run.getId());
                    assertEquals(GraphRunStatus.COMPLETED, done.getStatus());

                    var loaded = ctx.checkpointer()
                            .loadCheckpoint(graph, seed.threadId(), "", done.getHeadCheckpointId())
                            .orElseThrow();
                    @SuppressWarnings("unchecked")
                    List<CanonicalHistoryEntry> history =
                            (List<CanonicalHistoryEntry>) loaded.channelValues().get(CanonicalHistoryChannel.DEFAULT_NAME);
                    assertEquals(5, history.size());
                    assertInstanceOf(CanonicalHistoryEntry.class, history.getFirst());
                    assertTrue(history.get(2).isOffloaded());
                    assertNotNull(ctx.artifactStore()
                            .readText(seed.threadId(), history.get(2).artifactRef().artifactId())
                            .orElse(null));

                    WorkingContextView view =
                            (WorkingContextView) loaded.channelValues().get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL);
                    assertEquals(1, view.compactionCount());
                    assertTrue(view.promptCacheAnchorSeq() > 0L);

                    ContextProjector projector = new ContextProjector();
                    List<LlmMessage> projected = projector.project(
                            "system prompt", "frozen ref", WorkingContextView.empty(), history);
                    LlmMessage assistantCallMsg = projected.stream()
                            .filter(m -> m.role() == LlmRole.ASSISTANT && !m.toolCalls().isEmpty())
                            .findFirst()
                            .orElseThrow();
                    assertEquals("tc_1", assistantCallMsg.toolCalls().getFirst().id());
                    assertEquals("query_rows", assistantCallMsg.toolCalls().getFirst().name());
                });
    }
}
