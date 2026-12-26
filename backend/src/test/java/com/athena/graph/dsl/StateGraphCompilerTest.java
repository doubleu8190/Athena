package com.athena.graph.dsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphCompilationException;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.StateUpdate;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StateGraphCompilerTest {

    @Test
    void rejectsMissingEntryNodeAndReservedSeparatorsAndUnreachableNodes() {
        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addNode("a", (s, c) -> StateUpdate.empty())
                                .compile("gv_no_entry"));

        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addNode("bad:name", (s, c) -> StateUpdate.empty())
                                .entryPoint("bad:name")
                                .compile("gv_bad_colon"));

        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addNode("bad|name", (s, c) -> StateUpdate.empty())
                                .entryPoint("bad|name")
                                .compile("gv_bad_pipe"));

        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addNode("a", (s, c) -> StateUpdate.empty())
                                .addNode("orphan", (s, c) -> StateUpdate.empty())
                                .addEdge("a", GraphConstants.END)
                                .entryPoint("a")
                                .compile("gv_orphan"));
    }

    @Test
    void rejectsDanglingEdgeUnknownTriggerAndCyclicSubgraphReference() {
        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addNode("a", (s, c) -> StateUpdate.empty())
                                .addEdge("a", "missing")
                                .entryPoint("a")
                                .compile("gv_dangling"));

        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addNode("a", (s, c) -> StateUpdate.empty(), Set.of("unknown_ch"))
                                .entryPoint("a")
                                .compile("gv_bad_trigger"));

        CompiledGraph child =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("v", String.class, ""))
                        .addNode("leaf", (s, c) -> StateUpdate.of(Map.of("v", "ok")))
                        .addEdge("leaf", GraphConstants.END)
                        .entryPoint("leaf")
                        .compile("gv_same_id");

        assertThrows(
                GraphCompilationException.class,
                () ->
                        new StateGraphBuilder()
                                .addSubgraphNode(
                                        "sub",
                                        child,
                                        s -> Map.of(),
                                        (p, c) -> Map.of(),
                                        Set.of(),
                                        CapabilityPolicy.defaults())
                                .addEdge("sub", GraphConstants.END)
                                .entryPoint("sub")
                                .compile("gv_same_id"));
    }

    @Test
    void computesDeterministicIrSha256() {
        CompiledGraph g1 =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("a", String.class, ""))
                        .channel(LastValueChannel.of("b", Integer.class, 0))
                        .addNode("n1", (s, c) -> StateUpdate.empty())
                        .addNode("n2", (s, c) -> StateUpdate.empty())
                        .addEdge("n1", "n2")
                        .addEdge("n2", GraphConstants.END)
                        .entryPoint("n1")
                        .compile("gv_1");

        CompiledGraph g2 =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("b", Integer.class, 0))
                        .channel(LastValueChannel.of("a", String.class, ""))
                        .addNode("n2", (s, c) -> StateUpdate.empty())
                        .addNode("n1", (s, c) -> StateUpdate.empty())
                        .addEdge("n2", GraphConstants.END)
                        .addEdge("n1", "n2")
                        .entryPoint("n1")
                        .compile("gv_2");

        CompiledGraph g3 =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("a", String.class, ""))
                        .addNode("n1", (s, c) -> StateUpdate.empty())
                        .addEdge("n1", GraphConstants.END)
                        .entryPoint("n1")
                        .recursionLimit(10)
                        .compile("gv_3");

        assertEquals(g1.irSha256(), g2.irSha256());
        assertNotEquals(g1.irSha256(), g3.irSha256());
    }
}
