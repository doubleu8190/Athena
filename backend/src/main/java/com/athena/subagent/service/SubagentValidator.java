package com.athena.subagent.service;

import com.athena.common.BuiltinToolIds;
import com.athena.sandbox.SandboxModels;
import com.athena.subagent.enums.AvailableToolSourceType;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.model.SubagentModels.AvailableToolItemResponse;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * Subagent 纯字段校验与平台内置可选工具目录。
 */
final class SubagentValidator {

    static final List<AvailableToolItemResponse> BUILTIN_AVAILABLE_TOOLS = List.of(
            new AvailableToolItemResponse(
                    BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID,
                    "knowledge_search",
                    "检索已授权的企业知识库文档片段",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.SESSION_FILE_LIST_TOOL_ID,
                    "list_session_files",
                    "列出当前会话上传的文件清单",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.SESSION_FILE_READ_TOOL_ID,
                    "read_session_file",
                    "读取当前会话中指定文本文件内容",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.MEMORY_SEARCH_TOOL_ID,
                    "memory_search",
                    "检索用户的个人全局记忆与当前项目记忆",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.MEMORY_SAVE_TOOL_ID,
                    "memory_save",
                    "保存用户的长期偏好、事实、决策或工作经历",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.SESSION_HISTORY_SEARCH_TOOL_ID,
                    "search_session_history",
                    "检索当前会话早期对话与工具调用记录",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.TOOL_CALL_RESULT_GET_TOOL_ID,
                    "get_tool_call_result",
                    "按 tool_call_id 读取当前会话历史工具调用的原始入参与返回结果",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.SKILL_LOAD_TOOL_ID,
                    "skill_load",
                    "加载已启用技能的完整操作指南",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.SKILL_READ_RESOURCE_TOOL_ID,
                    "skill_read_resource",
                    "读取技能包内的模板或参考文件",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    BuiltinToolIds.SKILL_EXECUTE_TOOL_ID,
                    "skill_execute",
                    "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                    AvailableToolSourceType.BUILTIN,
                    false,
                    null,
                    null),
            new AvailableToolItemResponse(
                    SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                    SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                    "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本",
                    AvailableToolSourceType.BUILTIN,
                    true,
                    null,
                    null));

    static final Set<String> BUILTIN_TOOL_IDS = buildBuiltinToolIds();

    private SubagentValidator() {
    }

    private static Set<String> buildBuiltinToolIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (AvailableToolItemResponse item : BUILTIN_AVAILABLE_TOOLS) {
            ids.add(item.toolId());
        }
        return Set.copyOf(ids);
    }

    static String validateSlug(String raw) {
        if (raw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_slug_invalid");
        }
        String slug = raw.trim();
        if (!SubagentModels.SUBAGENT_SLUG_PATTERN.matcher(slug).matches()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_slug_invalid");
        }
        if (SubagentModels.RESERVED_SUBAGENT_SLUGS.contains(slug)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_slug_reserved");
        }
        return slug;
    }

    static String validateName(String raw) {
        if (raw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_name_invalid");
        }
        String name = raw.trim();
        if (name.isEmpty()
                || name.length() > SubagentModels.MAX_SUBAGENT_NAME_LENGTH
                || hasDisallowedControlChars(name, false)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_name_invalid");
        }
        return name;
    }

    static String validateDescription(String raw) {
        if (raw == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_description_invalid");
        }
        String desc = raw.trim();
        if (desc.isEmpty()
                || desc.length() > SubagentModels.MAX_SUBAGENT_DESCRIPTION_LENGTH
                || hasDisallowedControlChars(desc, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_description_invalid");
        }
        return desc;
    }

    static String validateSystemPrompt(String raw) {
        if (raw == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_system_prompt_invalid");
        }
        String prompt = raw.trim();
        if (prompt.isEmpty()
                || prompt.length() > SubagentModels.MAX_SUBAGENT_SYSTEM_PROMPT_LENGTH
                || hasDisallowedControlChars(prompt, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_system_prompt_invalid");
        }
        return prompt;
    }

    static Integer validateMaxLlmRequests(Integer raw) {
        if (raw == null) {
            return null;
        }
        if (raw < SubagentModels.MIN_SUBAGENT_MAX_LLM_REQUESTS
                || raw > SubagentModels.MAX_SUBAGENT_MAX_LLM_REQUESTS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_max_llm_requests_invalid");
        }
        return raw;
    }

    static Integer validateTimeoutSeconds(Integer raw) {
        if (raw == null) {
            return null;
        }
        if (raw < SubagentModels.MIN_SUBAGENT_TIMEOUT_SECONDS
                || raw > SubagentModels.MAX_SUBAGENT_TIMEOUT_SECONDS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_timeout_seconds_invalid");
        }
        return raw;
    }

    static String validateModelProfileIdSyntax(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String id = raw.trim();
        if (id.length() > SubagentModels.MAX_SUBAGENT_MODEL_PROFILE_ID_LENGTH
                || hasDisallowedControlChars(id, false)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_model_profile_id_invalid");
        }
        return id;
    }

    static List<String> normalizeAndValidateAllowedTools(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String item : raw) {
            deduped.add(validateSingleToolId(item));
        }
        if (deduped.size() > SubagentModels.MAX_SUBAGENT_ALLOWED_TOOLS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }
        return List.copyOf(deduped);
    }

    static List<String> extractNonBuiltinToolIds(List<String> toolIds) {
        List<String> nonBuiltin = new ArrayList<>();
        for (String id : toolIds) {
            if (!BUILTIN_TOOL_IDS.contains(id)) {
                nonBuiltin.add(id);
            }
        }
        return nonBuiltin;
    }

    private static String validateSingleToolId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }
        String toolId = raw.trim();
        if (toolId.length() > SubagentModels.MAX_SUBAGENT_TOOL_ID_LENGTH
                || hasDisallowedControlChars(toolId, false)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }
        if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_tool_forbidden");
        }
        return toolId;
    }

    static boolean hasDisallowedControlChars(String s, boolean allowWhitespace) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (isDisallowedControlChar(ch, allowWhitespace)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDisallowedControlChar(char ch, boolean allowWhitespace) {
        if (ch == 127) {
            return true;
        }
        if (ch >= 32) {
            return false;
        }
        return !allowWhitespace || (ch != '\n' && ch != '\r' && ch != '\t');
    }
}
