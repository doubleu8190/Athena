package com.athena.llm.client;

/**
 * 协议无关的流式增量事件回调接口。
 */
public interface LlmStreamListener {

    default void onContentDelta(String delta) {
    }

    default void onReasoningDelta(String delta) {
    }

    default void onToolCallDelta(
            int index, String callId, String nameDelta, String argumentsDelta) {
    }

    default void onCompleted(LlmStreamResult result) {
    }
}
