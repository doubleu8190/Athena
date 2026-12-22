package com.athena.common;

public final class BuiltinToolIds {

    private BuiltinToolIds() {
    }

    public static final String MEMORY_SAVE_TOOL_ID = "builtin_memory_save";
    public static final String MEMORY_SEARCH_TOOL_ID = "builtin_memory_search";
    public static final String MEMORY_UPDATE_TOOL_ID = "builtin_memory_update";
    public static final String MEMORY_DELETE_TOOL_ID = "builtin_memory_delete";
    public static final String SESSION_FILE_LIST_TOOL_ID = "builtin_session_file_list";
    public static final String SESSION_FILE_READ_TOOL_ID = "builtin_session_file_read";
    public static final String KNOWLEDGE_SEARCH_TOOL_ID = "builtin_knowledge_search";
    public static final String SESSION_HISTORY_SEARCH_TOOL_ID = "builtin_session_history_search";
    public static final String TOOL_CALL_RESULT_GET_TOOL_ID = "builtin_tool_call_result_get";
    public static final String TOOL_CALL_RESULT_GET_FUNCTION_NAME = "get_tool_call_result";
    public static final String REQUEST_USER_INPUT_TOOL_ID = "builtin_request_user_input";
    public static final String REQUEST_USER_INPUT_FUNCTION_NAME = "request_user_input";

    public static final String SKILL_LOAD_TOOL_ID = "builtin_skill_load";
    public static final String SKILL_READ_RESOURCE_TOOL_ID = "builtin_skill_read_resource";
    public static final String SKILL_EXECUTE_TOOL_ID = "builtin_skill_execute";

    public static boolean isToolCallResultGet(String nameOrId) {
        if (nameOrId == null || nameOrId.isBlank()) {
            return false;
        }
        String trimmed = nameOrId.trim();
        return TOOL_CALL_RESULT_GET_FUNCTION_NAME.equals(trimmed)
                || TOOL_CALL_RESULT_GET_TOOL_ID.equals(trimmed);
    }
}
