package com.athena.tool.runtime;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ToolPolicy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class AthenaToolPolicies {

    public static final Set<String> MAIN_AGENT_BASE_TOOLS =
            Set.of(
                    "builtin_dispatch_subagents",
                    "dispatch_subagents",
                    "builtin_request_user_input",
                    "request_user_input",
                    "builtin_memory_search",
                    "memory_search",
                    "builtin_memory_save",
                    "memory_save",
                    "builtin_memory_update",
                    "memory_update",
                    "builtin_memory_delete",
                    "memory_delete",
                    "builtin_session_file_list",
                    "list_session_files",
                    "builtin_session_file_read",
                    "read_session_file",
                    "builtin_session_history_search",
                    "search_session_history",
                    "builtin_tool_call_result_get",
                    "get_tool_call_result");

    private AthenaToolPolicies() {}

    public static CapabilityPolicy mainAgentDefault() {
        return CapabilityPolicy.defaults()
                .withToolPolicy(new ToolPolicy(MAIN_AGENT_BASE_TOOLS, Set.of(), true, List.of()));
    }

    public static CapabilityPolicy deriveSubagentPolicy(
            CapabilityPolicy parentPolicy,
            Set<String> allowedToolIds,
            Set<String> defaultToolIds,
            Set<String> forbiddenToolIds) {
        CapabilityPolicy base = parentPolicy == null ? CapabilityPolicy.defaults() : parentPolicy;
        ToolPolicy parentTools = base.toolPolicy();
        Set<String> mergedAllowed = new LinkedHashSet<>();
        if (allowedToolIds != null) {
            mergedAllowed.addAll(allowedToolIds);
        }
        if (defaultToolIds != null) {
            mergedAllowed.addAll(defaultToolIds);
        }
        Set<String> mergedDenied = new LinkedHashSet<>(parentTools.deniedTools());
        if (forbiddenToolIds != null) {
            mergedDenied.addAll(forbiddenToolIds);
        }
        // 子智能体允许集以自身白名单与默认工具为准，仅继承父级禁用项与审批覆盖约束。
        return base.withToolPolicy(
                new ToolPolicy(
                        mergedAllowed, mergedDenied, false, parentTools.approvalOverrides()));
    }

    public static CapabilityPolicy subagentRestricted(
            Set<String> allowedToolIds, Set<String> defaultToolIds, Set<String> forbiddenToolIds) {
        return deriveSubagentPolicy(
                CapabilityPolicy.defaults(), allowedToolIds, defaultToolIds, forbiddenToolIds);
    }
}
