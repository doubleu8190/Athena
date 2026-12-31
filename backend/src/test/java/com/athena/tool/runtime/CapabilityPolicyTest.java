package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.common.policy.ExecutionBudget;
import com.athena.common.policy.ModelPolicy;
import com.athena.common.policy.ToolAccessQuery;
import com.athena.common.policy.ToolPolicy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CapabilityPolicyTest {

    @Test
    void mainAgentDefaultPreservesExpectedToolBoundary() {
        CapabilityPolicy main = AthenaToolPolicies.mainAgentDefault();
        ToolPolicy toolPolicy = main.toolPolicy();

        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_memory_search", "memory_search", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_memory_save", "memory_save", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_memory_update", "memory_update", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_memory_delete", "memory_delete", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_session_file_list", "list_session_files", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_session_file_read", "read_session_file", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_session_history_search", "search_session_history", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_tool_call_result_get", "get_tool_call_result", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_dispatch_subagents", "dispatch_subagents", false, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_request_user_input", "request_user_input", false, false)));

        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("tool_1", "mcp__payroll_update", true, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_sandbox_execute", "sandbox_execute", true, false)));
        assertTrue(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_skill_load", "skill_load", false, true)));

        assertFalse(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_knowledge_search", "knowledge_search", false, false)));
        assertFalse(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_skill_load", "skill_load", false, false)));
        assertFalse(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_skill_execute", "skill_execute", false, false)));
        assertFalse(toolPolicy.allowsTool(ToolAccessQuery.of("builtin_sandbox_execute", "sandbox_execute", false, false)));
        assertFalse(toolPolicy.allowsTool(ToolAccessQuery.of("tool_1", "mcp__crm_query_customer", false, false)));
        assertFalse(toolPolicy.allowsTool(ToolAccessQuery.of("unknown", "unknown_tool", false, false)));
    }

    @Test
    void intersectMonotonicallyNarrowsBudgetsToolsModelsAndDataBoundary() {
        CapabilityPolicy graph = new CapabilityPolicy(
                new ExecutionBudget(40, 10, 100_000, Duration.ofSeconds(120)),
                new ToolPolicy(
                        Set.of("mcp:srv_hr:*", "builtin_memory_search"),
                        Set.of("mcp:srv_hr:delete_user"),
                        true,
                        List.of()),
                new ModelPolicy(Set.of("gpt-5", "claude-4"), "high"),
                new DataBoundary(Set.of("kb_1", "kb_2"), Set.of("org/acme")));

        CapabilityPolicy subgraph = new CapabilityPolicy(
                new ExecutionBudget(60, 4, 50_000, Duration.ofSeconds(60)),
                new ToolPolicy(
                        Set.of("mcp:srv_hr:query_*", "mcp:srv_fin:*"),
                        Set.of(),
                        true,
                        List.of()),
                new ModelPolicy(Set.of("gpt-5", "gemini-3"), "medium"),
                new DataBoundary(Set.of("kb_2", "kb_3"), Set.of("org/acme/hr")));

        CapabilityPolicy effective = graph.intersect(subgraph);
        assertEquals(40, effective.budget().maxSupersteps());
        assertEquals(4, effective.budget().maxFanOut());
        assertEquals(50_000, effective.budget().maxTokens());
        assertEquals(Duration.ofSeconds(60), effective.budget().nodeTimeout());

        assertTrue(effective.toolPolicy().allowsTool(new ToolAccessQuery("t1", "query_salary", "srv_hr", Set.of(), false, false)));
        assertFalse(effective.toolPolicy().allowsTool(new ToolAccessQuery("t2", "delete_user", "srv_hr", Set.of(), false, false)));
        assertFalse(effective.toolPolicy().allowsTool(new ToolAccessQuery("t3", "query_budget", "srv_fin", Set.of(), false, false)));
        assertFalse(effective.toolPolicy().allowsTool(ToolAccessQuery.of("builtin_memory_search", "memory_search", false, false)));

        assertTrue(effective.modelPolicy().allowsModel("gpt-5"));
        assertFalse(effective.modelPolicy().allowsModel("claude-4"));
        assertFalse(effective.modelPolicy().allowsModel("gemini-3"));

        assertTrue(effective.modelPolicy().allowsReasoningEffort("low"));
        assertTrue(effective.modelPolicy().allowsReasoningEffort("medium"));
        assertFalse(effective.modelPolicy().allowsReasoningEffort("high"));

        assertTrue(effective.dataBoundary().allowsKnowledgeBase("kb_2"));
        assertFalse(effective.dataBoundary().allowsKnowledgeBase("kb_1"));
        assertTrue(effective.dataBoundary().allowsStoreNamespace(List.of("org", "acme", "hr", "policies")));
        assertFalse(effective.dataBoundary().allowsStoreNamespace(List.of("org", "acme", "sales")));
    }

    @Test
    void disjointAllowedToolsIntersectionDeniesAllInsteadOfUnrestricting() {
        CapabilityPolicy p1 = CapabilityPolicy.defaults()
                .withToolPolicy(new ToolPolicy(Set.of("tool_a"), Set.of(), false, List.of()));
        CapabilityPolicy p2 = CapabilityPolicy.defaults()
                .withToolPolicy(new ToolPolicy(Set.of("tool_b"), Set.of(), false, List.of()));

        CapabilityPolicy effective = p1.intersect(p2);
        assertNotNull(effective.toolPolicy().allowedTools());
        assertTrue(effective.toolPolicy().allowedTools().isEmpty());
        assertFalse(effective.toolPolicy().allowsTool(ToolAccessQuery.of("tool_a", "tool_a", false, false)));
        assertFalse(effective.toolPolicy().allowsTool(ToolAccessQuery.of("tool_b", "tool_b", false, false)));
    }

    @Test
    void approvalOverridePrioritizesRequireApprovalRules() {
        CapabilityPolicy policy = CapabilityPolicy.defaults()
                .withToolPolicy(new ToolPolicy(
                        null,
                        Set.of(),
                        true,
                        List.of(
                                new ApprovalOverrideRule(
                                        "mcp:srv_pay:*", Map.of(), false),
                                new ApprovalOverrideRule(
                                        "mcp:srv_pay:transfer",
                                        Map.of("currency", "USD"),
                                        true))));

        ToolAccessQuery query = new ToolAccessQuery("t1", "transfer", "srv_pay", Set.of(), false, false);
        ApprovalOverrideRule matched = policy.toolPolicy()
                .matchApprovalOverride(query, Map.of("currency", "USD"), null)
                .orElseThrow();
        assertTrue(matched.requireApproval());
    }

    @Test
    void deriveSubagentPolicyPreservesWhitelistedMcpToolsAndParentDenyConstraints() {
        ApprovalOverrideRule override = new ApprovalOverrideRule("mcp:srv_pay:*", Map.of(), true);
        CapabilityPolicy main = AthenaToolPolicies.mainAgentDefault()
                .withToolPolicy(AthenaToolPolicies.mainAgentDefault().toolPolicy()
                        .withDeniedTools(Set.of("mcp_payroll_blocked"))
                        .withApprovalOverrides(List.of(override)));

        CapabilityPolicy sub = AthenaToolPolicies.deriveSubagentPolicy(
                main,
                Set.of("mcp_payroll_list", "mcp_payroll_blocked"),
                Set.of("builtin_memory_search"),
                Set.of("builtin_dispatch_subagents"));

        assertTrue(sub.toolPolicy().allowsTool(
                ToolAccessQuery.of("mcp_payroll_list", "mcp__payroll_list", false, false)));
        assertTrue(sub.toolPolicy().allowsTool(
                ToolAccessQuery.of("builtin_memory_search", "memory_search", false, false)));
        assertFalse(sub.toolPolicy().allowsTool(
                ToolAccessQuery.of("mcp_payroll_blocked", "mcp__payroll_blocked", false, false)));
        assertFalse(sub.toolPolicy().allowsTool(
                ToolAccessQuery.of("builtin_dispatch_subagents", "dispatch_subagents", false, false)));
        assertFalse(sub.toolPolicy().allowApprovalTools());
        assertEquals(List.of(override), sub.toolPolicy().approvalOverrides());
    }
}
