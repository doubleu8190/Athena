package com.athena.graph.stage4;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.declarative.GraphSpecModels.BudgetsSpec;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.CompileResult;
import com.athena.graph.declarative.GraphSpecModels.EdgeSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.declarative.GraphSpecModels.PolicySpec;
import com.athena.conversation.nodes.ContextCompactNodeHandlerProvider;
import com.athena.conversation.nodes.LlmNodeHandlerProvider;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DeclarativeGraphCompilerIntegrationTest {

    private final CelExpressionEngine celEngine = new CelExpressionEngine();
    private final DeclarativeGraphCompiler compiler =
            new DeclarativeGraphCompiler(
                    celEngine,
                    new DeclarativeNodeActionRegistry(
                            List.of(new LlmNodeHandlerProvider(), new ContextCompactNodeHandlerProvider())));

    @Test
    void validWorkflowCompilesWithDeterministicHash() {
        GraphSpec spec = new GraphSpec(
                1,
                "payroll_review",
                "薪酬稽核",
                "compact",
                24,
                Map.of(
                        "working_context", new ChannelSpec("last_value", null, null, null, 1),
                        "risk_level", new ChannelSpec("last_value", null, null, null, 1),
                        "audit_items", new ChannelSpec("reducer", "append_list", null, null, 1)),
                List.of(
                        new NodeSpec("compact", "context_compact_node", "压缩", Map.of("output_channel", "working_context"), null, null),
                        new NodeSpec(
                                "router",
                                "branch_router_node",
                                "风险路由",
                                Map.of(
                                        "cases", List.of(Map.of("id", "high", "expr", "state.risk_level == 'HIGH'", "target", "approval")),
                                        "default_target", "__END__"),
                                null,
                                null),
                        new NodeSpec(
                                "approval",
                                "human_task_node",
                                "主管审批",
                                Map.of("interrupt_type", "TOOL_APPROVAL", "editable_schema", Map.of("properties", Map.of("comment", Map.of("type", "string")))),
                                null,
                                null)),
                List.of(
                        new EdgeSpec("e1", "compact", "router", "STATIC", null, null),
                        new EdgeSpec("e2", "approval", "__END__", "STATIC", null, null)),
                new PolicySpec(List.of("mcp:*"), List.of(), null, null, new BudgetsSpec(24, 120000L, 4, 30000L), null),
                Map.of());

        CompileResult r1 = compiler.compile("gv_1", spec, GraphReferenceLookup.permissive(), true);
        CompileResult r2 = compiler.compile("gv_1", spec, GraphReferenceLookup.permissive(), true);

        assertTrue(r1.valid(), () -> "Expected valid spec, diagnostics=" + r1.diagnostics());
        assertNotNull(r1.compiledGraph());
        assertEquals(r1.irSha256(), r2.irSha256());
        assertEquals(3, r1.compiledGraph().nodeDescriptors().size());
    }

    @Test
    void detectsUnreachableNodeMissingDefaultTargetAndCelTypeError() {
        GraphSpec spec = new GraphSpec(
                1,
                "invalid_router",
                "无效路由",
                "router",
                12,
                Map.of("risk_level", new ChannelSpec("last_value", null, null, null, 1)),
                List.of(
                        new NodeSpec(
                                "router",
                                "branch_router_node",
                                "路由",
                                Map.of("cases", List.of(Map.of("id", "bad", "expr", "1 + 2", "target", "__END__"))),
                                null,
                                null),
                        new NodeSpec("orphan", "context_compact_node", "孤立节点", Map.of(), null, null)),
                List.of(),
                null,
                null);

        CompileResult res = compiler.compile("gv_bad", spec, GraphReferenceLookup.permissive(), true);
        assertFalse(res.valid());
        assertTrue(res.diagnostics().stream().anyMatch(d -> "ROUTER_DEFAULT_TARGET_REQUIRED".equals(d.code())));
        assertTrue(res.diagnostics().stream().anyMatch(d -> "CEL_BOOL_INVALID".equals(d.code()) && "router".equals(d.nodeId())));
        assertTrue(res.diagnostics().stream().anyMatch(d -> "NODE_UNREACHABLE".equals(d.code()) && "orphan".equals(d.nodeId())));
    }

    @Test
    void detectsParallelLastValueConflictAndProtectedEditableField() {
        GraphSpec spec = new GraphSpec(
                1,
                "conflict_and_security",
                "冲突与安全校验",
                "entry",
                12,
                Map.of("shared_out", new ChannelSpec("last_value", null, null, null, 1)),
                List.of(
                        new NodeSpec("entry", "context_compact_node", "入口", Map.of(), null, null),
                        new NodeSpec("w1", "tool_exec_node", "写1", Map.of("output_channel", "shared_out"), null, null),
                        new NodeSpec(
                                "w2",
                                "human_task_node",
                                "写2",
                                Map.of(
                                        "output_channel", "shared_out",
                                        "editable_schema", Map.of("properties", Map.of("operator_id", Map.of("type", "string")))),
                                null,
                                null)),
                List.of(
                        new EdgeSpec("e1", "entry", "w1", "STATIC", null, null),
                        new EdgeSpec("e2", "entry", "w2", "STATIC", null, null)),
                null,
                null);

        CompileResult res = compiler.compile("gv_sec", spec, GraphReferenceLookup.permissive(), true);
        assertFalse(res.valid());
        assertTrue(res.diagnostics().stream().anyMatch(d -> "PARALLEL_LAST_VALUE_CONFLICT".equals(d.code())));
        assertTrue(res.diagnostics().stream().anyMatch(d -> "IDENTITY_PARAM_EDITABLE_FORBIDDEN".equals(d.code()) && "w2".equals(d.nodeId())));
    }

    @Test
    void detectsSubgraphCycle() {
        Map<String, Object> cyclicChildSpec = Map.of(
                "schema_version", 1,
                "slug", "child_loop",
                "name", "child",
                "entry_node", "sub",
                "nodes", List.of(Map.of("id", "sub", "type", "subgraph_node", "config", Map.of("graph_slug", "parent_loop"))),
                "edges", List.of());

        GraphReferenceLookup lookup = new GraphReferenceLookup() {
            @Override
            public boolean modelProfileExists(String modelProfileId) {
                return true;
            }

            @Override
            public boolean promptVersionExists(String promptVersionId) {
                return true;
            }

            @Override
            public boolean toolPatternMatchesAny(String toolPattern) {
                return true;
            }

            @Override
            public Optional<SubgraphRefInfo> findSubgraphByVersionId(String graphVersionId) {
                return Optional.empty();
            }

            @Override
            public Optional<SubgraphRefInfo> findLatestPublishedSubgraphBySlug(String slug) {
                if ("child_loop".equals(slug)) {
                    return Optional.of(new SubgraphRefInfo(
                            "g1", "v1", GraphVersionStatus.PUBLISHED, compiler.fromMap(cyclicChildSpec)));
                }
                return Optional.empty();
            }

            @Override
            public Set<String> identityBoundParams() {
                return Set.of("operator_id");
            }
        };

        GraphSpec parent = new GraphSpec(
                1,
                "parent_loop",
                "父图",
                "sub",
                12,
                Map.of(),
                List.of(new NodeSpec("sub", "subgraph_node", "子图", Map.of("graph_slug", "child_loop"), null, null)),
                List.of(),
                null,
                null);

        CompileResult res = compiler.compile("gv_cyc", parent, lookup, true);
        assertFalse(res.valid());
        assertTrue(res.diagnostics().stream().anyMatch(d -> "SUBGRAPH_CYCLE_DETECTED".equals(d.code())));
    }
}
