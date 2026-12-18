package com.athena.run.worker;

import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.TokenCounter;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按消息实例缓存 BPE Token 计数，并在消息列表新增、替换或删除时以增量方式维护总 Token 数。
 */
public final class MessageTokenCache {

    private final TokenCounter tokenCounter;
    private final String encoding;
    private final IdentityHashMap<ChatMessage, Integer> tokensByMessage = new IdentityHashMap<>();
    private final IdentityHashMap<ChatMessage, Integer> currentOccurrences = new IdentityHashMap<>();
    private int totalTokens;

    public MessageTokenCache(TokenCounter tokenCounter, String encoding) {
        this.tokenCounter = tokenCounter;
        this.encoding = encoding;
    }

    public int countMessages(List<ChatMessage> messages) {
        IdentityHashMap<ChatMessage, Integer> nextOccurrences = new IdentityHashMap<>();
        if (messages != null) {
            for (ChatMessage message : messages) {
                nextOccurrences.merge(message, 1, Integer::sum);
            }
        }
        subtractRemovedMessages(nextOccurrences);
        addNewMessages(nextOccurrences);
        currentOccurrences.clear();
        currentOccurrences.putAll(nextOccurrences);
        return totalTokens;
    }

    public int totalTokens() {
        return totalTokens;
    }

    private void subtractRemovedMessages(IdentityHashMap<ChatMessage, Integer> nextOccurrences) {
        for (Map.Entry<ChatMessage, Integer> entry : currentOccurrences.entrySet()) {
            int remaining = nextOccurrences.getOrDefault(entry.getKey(), 0);
            if (remaining < entry.getValue()) {
                totalTokens -= tokenCount(entry.getKey()) * (entry.getValue() - remaining);
                if (remaining == 0) {
                    tokensByMessage.remove(entry.getKey());
                }
            }
        }
    }

    private void addNewMessages(IdentityHashMap<ChatMessage, Integer> nextOccurrences) {
        for (Map.Entry<ChatMessage, Integer> entry : nextOccurrences.entrySet()) {
            int previous = currentOccurrences.getOrDefault(entry.getKey(), 0);
            if (entry.getValue() > previous) {
                totalTokens += tokenCount(entry.getKey()) * (entry.getValue() - previous);
            }
        }
    }

    private int tokenCount(ChatMessage message) {
        Integer cached = tokensByMessage.get(message);
        if (cached != null) {
            return cached;
        }
        int counted = ContextBudgetCalculator.countChatMessageTokens(message, tokenCounter, encoding);
        tokensByMessage.put(message, counted);
        return counted;
    }
}
