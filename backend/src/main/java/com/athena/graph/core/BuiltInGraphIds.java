package com.athena.graph.core;

public final class BuiltInGraphIds {

    // 保留历史 gv_ 前缀以兼容 V25 持久化契约及既有外键引用
    public static final String CONVERSATION_GRAPH_VERSION_ID = "gv_athena_conversation_v1";
    public static final String CONVERSATION_GRAPH_ID = "grd_athena_conversation";
    public static final String CONVERSATION_GRAPH_SLUG = "athena_conversation";
    public static final String CONVERSATION_FINAL_ANSWER_CHANNEL = "final_answer";
    public static final String CONVERSATION_PLAN_CHANNEL = "execution_plan";

    private static final int MIN_CONVERSATION_RECURSION_LIMIT = 4;

    private BuiltInGraphIds() {}

    public static int computeConversationRecursionLimit(int subagentDefaultMaxLlmRequests) {
        return Math.max(MIN_CONVERSATION_RECURSION_LIMIT, subagentDefaultMaxLlmRequests * 3 + 6);
    }
}
