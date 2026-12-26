package com.athena.graph.topology;

import com.athena.graph.core.BarrierChannel;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.EdgeRouter;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.ReducerChannel;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

public final class BuiltInTopologies {

    public static final String SUPERVISOR_MAP_REDUCE_VERSION_ID = "grv_builtin_supervisor_map_reduce_v1";
    public static final String SWARM_HANDOFF_VERSION_ID = "grv_builtin_swarm_handoff_v1";
    public static final String PLAN_AND_EXECUTE_VERSION_ID = "grv_builtin_plan_and_execute_v1";
    public static final String ACTOR_CRITIC_VERSION_ID = "grv_builtin_actor_critic_v1";

    private BuiltInTopologies() {
    }

    public static Map<String, CompiledGraph> defaultTemplates() {
        CompiledGraph defaultSpecialist = new StateGraphBuilder()
                .channel(LastValueChannel.of("result", String.class, ""))
                .addNode("work", (state, ctx) -> StateUpdate.of(Map.of("result", String.valueOf(state.inputPayload()))))
                .addEdge("work", GraphConstants.END)
                .entryPoint("work")
                .compile("grv_builtin_specialist_v1");

        CompiledGraph supervisor = supervisorMapReduce(
                SUPERVISOR_MAP_REDUCE_VERSION_ID,
                state -> List.of(new Send("specialist", Map.of("branch_id", "default", "input", state.inputPayload()))),
                Map.of("specialist", defaultSpecialist),
                Set.of("default"),
                (state, ctx) -> StateUpdate.of(Map.of(
                        "final_summary", String.valueOf(state.get("specialist_results")))),
                CapabilityPolicy.defaults());

        CompiledGraph swarm = swarmHandoff(
                SWARM_HANDOFF_VERSION_ID,
                "triage",
                Map.of(
                        "triage", (state, ctx) -> new Command(
                                Map.of("active_agent", "specialist", "handoff_log", "triage->specialist"),
                                "specialist",
                                com.athena.graph.core.GraphScope.CURRENT),
                        "specialist", (state, ctx) -> new Command(
                                Map.of("result", String.valueOf(state.inputPayload())),
                                GraphConstants.END,
                                com.athena.graph.core.GraphScope.CURRENT)),
                CapabilityPolicy.defaults(),
                16);

        CompiledGraph planExec = planAndExecute(
                PLAN_AND_EXECUTE_VERSION_ID,
                (state, ctx) -> StateUpdate.of(Map.of("plan", List.of(Map.of("step", 1, "task", state.inputPayload())))),
                plan -> plan.stream().map(step -> new Send("executor", step)).toList(),
                (state, ctx) -> StateUpdate.of(Map.of("step_results", Map.of("done", true, "input", state.inputPayload()))),
                (state, ctx) -> new Command(
                        Map.of("final_answer", String.valueOf(state.get("step_results"))),
                        GraphConstants.END,
                        com.athena.graph.core.GraphScope.CURRENT),
                CapabilityPolicy.defaults(),
                24);

        CompiledGraph actorCritic = actorCritic(
                ACTOR_CRITIC_VERSION_ID,
                (state, ctx) -> {
                    int rev = state.get("revision") instanceof Number n ? n.intValue() : 0;
                    return StateUpdate.of(Map.of("draft", "draft-" + (rev + 1), "revision", rev + 1));
                },
                (state, ctx) -> StateUpdate.of(Map.of("verdict", "PASS", "critique", "ok")),
                3,
                CapabilityPolicy.defaults());

        Map<String, CompiledGraph> templates = new java.util.LinkedHashMap<>();
        templates.put(SUPERVISOR_MAP_REDUCE_VERSION_ID, supervisor);
        templates.put(SWARM_HANDOFF_VERSION_ID, swarm);
        templates.put(PLAN_AND_EXECUTE_VERSION_ID, planExec);
        templates.put(ACTOR_CRITIC_VERSION_ID, actorCritic);
        return java.util.Collections.unmodifiableMap(templates);
    }

    public static CompiledGraph supervisorMapReduce(
            String graphVersionId,
            Function<com.athena.graph.core.NodeStateView, List<Send>> fanOutPlanner,
            Map<String, CompiledGraph> specialists,
            Set<String> expectedBranches,
            NodeAction reducerAction,
            CapabilityPolicy policy) {
        StateGraphBuilder builder = new StateGraphBuilder()
                .channel(ReducerChannel.appendList("specialist_results", Map.class))
                .channel(BarrierChannel.of("specialist_gate", expectedBranches))
                .channel(LastValueChannel.of("final_summary", String.class, ""))
                .defaultPolicy(policy == null ? CapabilityPolicy.defaults() : policy)
                .addNode(
                        "supervisor",
                        (state, ctx) -> new SendBatch(fanOutPlanner.apply(state), Map.of()))
                .addNode("reducer", reducerAction, Set.of("specialist_gate"))
                .addEdge("reducer", GraphConstants.END)
                .entryPoint("supervisor");

        Set<String> specialistNames = specialists.keySet();
        builder.addConditionalEdge("supervisor", s -> List.of(), specialistNames);
        for (Map.Entry<String, CompiledGraph> entry : specialists.entrySet()) {
            String key = entry.getKey();
            builder.addSubgraphNode(
                    key,
                    entry.getValue(),
                    state -> state.inputPayload(),
                    (parentState, childState) -> {
                        String branchId = String.valueOf(
                                parentState.inputPayload().getOrDefault("branch_id", key));
                        return Map.of(
                                "specialist_results",
                                Map.of("specialist", key, "branch_id", branchId, "output", childState),
                                "specialist_gate",
                                branchId);
                    },
                    Set.of(),
                    CapabilityPolicy.defaults());
        }
        return builder.compile(graphVersionId);
    }

    public static CompiledGraph swarmHandoff(
            String graphVersionId,
            String entryAgent,
            Map<String, NodeAction> agents,
            CapabilityPolicy policy,
            int recursionLimit) {
        StateGraphBuilder builder = new StateGraphBuilder()
                .channel(LastValueChannel.of("active_agent", String.class, entryAgent))
                .channel(ReducerChannel.appendList("handoff_log", String.class))
                .channel(LastValueChannel.of("result", String.class, ""))
                .defaultPolicy(policy == null ? CapabilityPolicy.defaults() : policy)
                .recursionLimit(recursionLimit)
                .entryPoint(entryAgent);

        Set<String> targets = new java.util.LinkedHashSet<>(agents.keySet());
        targets.add(GraphConstants.END);
        for (Map.Entry<String, NodeAction> entry : agents.entrySet()) {
            String name = entry.getKey();
            builder.addNode(name, entry.getValue());
            builder.addConditionalEdge(name, s -> List.of(), targets);
        }
        return builder.compile(graphVersionId);
    }

    public static CompiledGraph planAndExecute(
            String graphVersionId,
            NodeAction plannerAction,
            Function<List<Map<String, Object>>, List<Send>> dispatcher,
            NodeAction executorAction,
            BiFunction<com.athena.graph.core.NodeStateView, com.athena.graph.core.NodeContext, Command> replanAction,
            CapabilityPolicy policy,
            int recursionLimit) {
        return new StateGraphBuilder()
                .channel(LastValueChannel.of("plan", List.class, List.of()))
                .channel(ReducerChannel.appendList("step_results", Map.class))
                .channel(LastValueChannel.of("final_answer", String.class, ""))
                .defaultPolicy(policy == null ? CapabilityPolicy.defaults() : policy)
                .recursionLimit(recursionLimit)
                .addNode("planner", plannerAction)
                .addNode(
                        "plan_review",
                        (state, ctx) -> {
                            String interruptId = "plan_review:" + ctx.taskId();
                            Object decision = ctx.resumePayloadFor(interruptId);
                            if (decision == null) {
                                decision = ctx.resumePayloadFor("plan_review_" + ctx.threadId());
                            }
                            if (decision == null) {
                                return InterruptSignal.of(
                                        new InterruptSpec(
                                                interruptId,
                                                InterruptType.PLAN_REVIEW,
                                                Map.of("plan", state.get("plan")),
                                                Map.of("plan", "array"),
                                                Map.of("mode", "SESSION_OWNER")),
                                        Map.of());
                            }
                            if (decision instanceof List<?> revised) {
                                return StateUpdate.of(Map.of("plan", revised));
                            }
                            return StateUpdate.empty();
                        })
                .addNode(
                        "dispatcher",
                        (state, ctx) -> {
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> plan =
                                    state.get("plan") instanceof List<?> l
                                            ? (List<Map<String, Object>>) l
                                            : List.of();
                            return new SendBatch(dispatcher.apply(plan), Map.of());
                        })
                .addNode("executor", executorAction)
                .addNode("replan", replanAction::apply)
                .addEdge("planner", "plan_review")
                .addEdge("plan_review", "dispatcher")
                .addConditionalEdge("dispatcher", s -> List.of(), Set.of("executor"))
                .addEdge("executor", "replan")
                .addConditionalEdge("replan", s -> List.of(), Set.of("dispatcher", GraphConstants.END))
                .entryPoint("planner")
                .compile(graphVersionId);
    }

    public static CompiledGraph actorCritic(
            String graphVersionId,
            NodeAction actorAction,
            NodeAction criticAction,
            int maxRevisions,
            CapabilityPolicy policy) {
        return new StateGraphBuilder()
                .channel(LastValueChannel.of("draft", String.class, ""))
                .channel(LastValueChannel.of("critique", String.class, ""))
                .channel(LastValueChannel.of("verdict", String.class, "REVISE"))
                .channel(LastValueChannel.of("revision", Integer.class, 0))
                .defaultPolicy(policy == null ? CapabilityPolicy.defaults() : policy)
                .recursionLimit(Math.max(4, maxRevisions * 3 + 4))
                .addNode("actor", actorAction)
                .addNode("critic", criticAction)
                .addEdge("actor", "critic")
                .addConditionalEdge(
                        "critic",
                        EdgeRouter.single(state -> {
                            String verdict = String.valueOf(state.get("verdict"));
                            int revision = state.get("revision") instanceof Number n ? n.intValue() : 0;
                            if ("PASS".equalsIgnoreCase(verdict) || revision >= maxRevisions) {
                                return GraphConstants.END;
                            }
                            return "actor";
                        }),
                        Set.of("actor", GraphConstants.END))
                .entryPoint("actor")
                .compile(graphVersionId);
    }
}
