package com.athena.tool.runtime;

import java.util.Map;

/**
 * 会话历史与工具调用原值回查端口接口，由 run 模块实现并注入内置工具执行器。
 */
public interface SessionHistoryRecallPort {

    Map<String, Object> search(
            String sessionId, String ownerId, String query, String scope, int limit);

    default Map<String, Object> search(
            String sessionId,
            String ownerId,
            String query,
            String scope,
            int limit,
            Long startSeq,
            Long endSeq) {
        return search(sessionId, ownerId, query, scope, limit);
    }

    Map<String, Object> getToolCallResult(
            String sessionId,
            String ownerId,
            String toolCallId,
            String part,
            boolean includeArguments,
            int offset,
            int length);

    default Map<String, Object> getToolCallResult(
            String sessionId,
            String ownerId,
            String toolCallId,
            String part,
            boolean includeArguments,
            int offset,
            int length,
            String query) {
        return getToolCallResult(sessionId, ownerId, toolCallId, part, includeArguments, offset, length);
    }
}
