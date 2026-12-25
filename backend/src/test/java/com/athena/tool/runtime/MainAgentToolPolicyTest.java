package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MainAgentToolPolicyTest {

    @Test
    void allowsConversationContextAndSubagentDispatchTools() {
        assertTrue(MainAgentToolPolicy.allows("builtin_memory_search", "memory_search"));
        assertTrue(MainAgentToolPolicy.allows("builtin_memory_save", "memory_save"));
        assertTrue(MainAgentToolPolicy.allows("builtin_memory_update", "memory_update"));
        assertTrue(MainAgentToolPolicy.allows("builtin_memory_delete", "memory_delete"));
        assertTrue(MainAgentToolPolicy.allows("builtin_session_file_list", "list_session_files"));
        assertTrue(MainAgentToolPolicy.allows("builtin_session_file_read", "read_session_file"));
        assertTrue(MainAgentToolPolicy.allows(
                "builtin_session_history_search", "search_session_history"));
        assertTrue(MainAgentToolPolicy.allows(
                "builtin_tool_call_result_get", "get_tool_call_result"));
        assertTrue(MainAgentToolPolicy.allows("builtin_dispatch_subagents", "dispatch_subagents"));
        assertTrue(MainAgentToolPolicy.allowsName("dispatch_subagents"));
        assertTrue(MainAgentToolPolicy.allows(
                "builtin_request_user_input", "request_user_input"));
        assertTrue(MainAgentToolPolicy.allowsName("request_user_input"));
    }

    @Test
    void allowsApprovalAndInteractionToolsWithoutOpeningOrdinaryBusinessTools() {
        assertTrue(MainAgentToolPolicy.allowsForMainAgent(
                "builtin_sandbox_execute", "sandbox_execute", true, false));
        assertTrue(MainAgentToolPolicy.allowsForMainAgent(
                "mcp_tool_1", "mcp__crm_update_customer", true, false));
        assertTrue(MainAgentToolPolicy.allowsForMainAgent(
                "builtin_skill_load", "skill_load", false, true));
        assertTrue(MainAgentToolPolicy.allowsForMainAgent(
                "builtin_skill_execute", "skill_execute", true, true));
        assertFalse(MainAgentToolPolicy.allowsForMainAgent(
                "builtin_sandbox_execute", "sandbox_execute", false, false));
        assertFalse(MainAgentToolPolicy.allowsForMainAgent(
                "mcp_tool_1", "mcp__crm_query_customer", false, false));
        assertFalse(MainAgentToolPolicy.allows("builtin_knowledge_search", "knowledge_search"));
        assertFalse(MainAgentToolPolicy.allows("builtin_skill_load", "skill_load"));
        assertFalse(MainAgentToolPolicy.allows("builtin_skill_read_resource", "skill_read_resource"));
        assertFalse(MainAgentToolPolicy.allows("builtin_skill_execute", "skill_execute"));
        assertFalse(MainAgentToolPolicy.allows("builtin_sandbox_execute", "sandbox_execute"));
        assertFalse(MainAgentToolPolicy.allowsForMainAgent(
                "builtin_knowledge_search", "knowledge_search", false, false));
        assertFalse(MainAgentToolPolicy.allows("tool_1", "mcp__crm_query_customer"));
        assertFalse(MainAgentToolPolicy.allowsName("mcp__crm_query_customer"));
        assertFalse(MainAgentToolPolicy.allowsName("unknown_tool"));
        assertFalse(MainAgentToolPolicy.allowsName(null));
    }
}
