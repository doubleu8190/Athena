package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.CapabilityPolicy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy.DataBoundary;
import com.athena.common.policy.CapabilityPolicy.ToolAccessQuery;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CapabilityPolicyTest {

    @Test
    void mainAgentDefaultPreservesExpectedToolBoundary() {
        CapabilityPolicy main = CapabilityPolicy.mainAgentDefault();

        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_memory_search", "memory_search", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_memory_save", "memory_save", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_memory_update", "memory_update", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_memory_delete", "memory_delete", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_session_file_list", "list_session_files", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_session_file_read", "read_session_file", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_session_history_search", "search_session_history", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_tool_call_result_get", "get_tool_call_result", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_dispatch_subagents", "dispatch_subagents", false, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_request_user_input", "request_user_input", false, false)));

        assertTrue(main.allowsTool(ToolAccessQuery.of("tool_1", "mcp__payroll_update", true, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_sandbox_execute", "sandbox_execute", true, false)));
        assertTrue(main.allowsTool(ToolAccessQuery.of("builtin_skill_load", "skill_load", false, true)));

        assertFalse(main.allowsTool(ToolAccessQuery.of("builtin_knowledge_search", "knowledge_search", false, false)));
        assertFalse(main.allowsTool(ToolAccessQuery.of("builtin_skill_load", "skill_load", false, false)));
        assertFalse(main.allowsTool(ToolAccessQuery.of("builtin_skill_execute", "skill_execute", false, false)));
        assertFalse(main.allowsTool(ToolAccessQuery.of("builtin_sandbox_execute", "sandbox_execute", false, false)));
        assertFalse(main.allowsTool(ToolAccessQuery.of("tool_1", "mcp__crm_query_customer", false, false)));
        assertFalse(main.allowsTool(ToolAccessQuery.of("unknown", "unknown_tool", false, false)));
    }

    @Test
    void intersectMonotonicallyNarrowsBudgetsToolsModelsAndDataBoundary() {
        CapabilityPolicy graph = CapabilityPolicy.builder()
                .maxSupersteps(40)
                .maxFanOut(10)
                .maxTokens(100_000)
                .nodeTimeout(Duration.ofSeconds(120))
                .allowedTools(Set.of("mcp:srv_hr:*", "builtin_memory_search"))
                .deniedTools(Set.of("mcp:srv_hr:delete_user"))
                .allowedModels(Set.of("gpt-5", "claude-4"))
                .maxReasoningEffort("high")
                .dataBoundary(new DataBoundary(Set.of("kb_1", "kb_2"), Set.of("org/acme")))
                .build();

        CapabilityPolicy subgraph = CapabilityPolicy.builder()
                .maxSupersteps(60)
                .maxFanOut(4)
                .maxTokens(50_000)
                .nodeTimeout(Duration.ofSeconds(60))
                .allowedTools(Set.of("mcp:srv_hr:query_*", "mcp:srv_fin:*"))
                .allowedModels(Set.of("gpt-5", "gemini-3"))
                .maxReasoningEffort("medium")
                .dataBoundary(new DataBoundary(Set.of("kb_2", "kb_3"), Set.of("org/acme/hr")))
                .build();

        CapabilityPolicy effective = graph.intersect(subgraph);
        assertEquals(40, effective.maxSupersteps());
        assertEquals(4, effective.maxFanOut());
        assertEquals(50_000, effective.maxTokens());
        assertEquals(Duration.ofSeconds(60), effective.nodeTimeout());

        assertTrue(effective.allowsTool(new ToolAccessQuery("t1", "query_salary", "srv_hr", Set.of(), false, false)));
        assertFalse(effective.allowsTool(new ToolAccessQuery("t2", "delete_user", "srv_hr", Set.of(), false, false)));
        assertFalse(effective.allowsTool(new ToolAccessQuery("t3", "query_budget", "srv_fin", Set.of(), false, false)));
        assertFalse(effective.allowsTool(ToolAccessQuery.of("builtin_memory_search", "memory_search", false, false)));

        assertTrue(effective.allowsModel("gpt-5"));
        assertFalse(effective.allowsModel("claude-4"));
        assertFalse(effective.allowsModel("gemini-3"));

        assertTrue(effective.allowsReasoningEffort("low"));
        assertTrue(effective.allowsReasoningEffort("medium"));
        assertFalse(effective.allowsReasoningEffort("high"));

        assertTrue(effective.dataBoundary().allowsKnowledgeBase("kb_2"));
        assertFalse(effective.dataBoundary().allowsKnowledgeBase("kb_1"));
        assertTrue(effective.allowsStoreNamespace(List.of("org", "acme", "hr", "policies")));
        assertFalse(effective.allowsStoreNamespace(List.of("org", "acme", "sales")));
    }

    @Test
    void disjointAllowedToolsIntersectionDeniesAllInsteadOfUnrestricting() {
        CapabilityPolicy p1 = CapabilityPolicy.builder()
                .allowedTools(Set.of("tool_a"))
                .allowApprovalTools(false)
                .build();
        CapabilityPolicy p2 = CapabilityPolicy.builder()
                .allowedTools(Set.of("tool_b"))
                .allowApprovalTools(false)
                .build();

        CapabilityPolicy effective = p1.intersect(p2);
        assertNotNull(effective.allowedTools());
        assertTrue(effective.allowedTools().isEmpty());
        assertFalse(effective.allowsTool(ToolAccessQuery.of("tool_a", "tool_a", false, false)));
        assertFalse(effective.allowsTool(ToolAccessQuery.of("tool_b", "tool_b", false, false)));
    }

    @Test
    void approvalOverridePrioritizesRequireApprovalRules() {
        CapabilityPolicy policy = CapabilityPolicy.builder()
                .approvalOverrides(List.of(
                        new ApprovalOverrideRule(
                                "mcp:srv_pay:*", Map.of(), false, Map.of("mode", "SESSION_OWNER")),
                        new ApprovalOverrideRule(
                                "mcp:srv_pay:transfer",
                                Map.of("currency", "USD"),
                                true,
                                Map.of("mode", "ROLE_GROUP", "role_ids", List.of("finance_admin")))))
                .build();

        ToolAccessQuery query = new ToolAccessQuery("t1", "transfer", "srv_pay", Set.of(), false, false);
        ApprovalOverrideRule matched = policy.matchApprovalOverride(query, Map.of("currency", "USD"))
                .orElseThrow();
        assertTrue(matched.requireApproval());
        assertEquals("ROLE_GROUP", matched.routingPolicy().get("mode"));
    }
}
