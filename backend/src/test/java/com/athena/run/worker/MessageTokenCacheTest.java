package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.TokenCounter;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MessageTokenCacheTest {

    private final TokenCounter tokenCounter = new TokenCounter();

    private static final class CountingTokenCounter extends TokenCounter {
        private int countCalls;

        @Override
        public int countTokens(String text, String tokenizerEncoding) {
            countCalls++;
            return super.countTokens(text, tokenizerEncoding);
        }
    }

    private static List<LlmMessage> sampleMessages() {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "system prompt"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        messages.add(LlmMessage.ofAssistantToolCalls(
                "",
                List.of(new LlmToolCall("call_1", "fetch_data", "{}"))));
        messages.add(LlmMessage.ofToolResult("call_1", "tool result"));
        return messages;
    }

    @Test
    void countsUnchangedMessagesOnceAndMatchesFullCounting() {
        CountingTokenCounter counting = new CountingTokenCounter();
        MessageTokenCache cache = new MessageTokenCache(counting, "o200k_base");
        List<LlmMessage> messages = sampleMessages();

        int first = cache.countMessages(messages);
        assertEquals(ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"), first);
        assertTrue(counting.countCalls > 0);

        int callsAfterFirst = counting.countCalls;
        assertEquals(first, cache.countMessages(messages));
        assertEquals(callsAfterFirst, counting.countCalls);
        assertEquals(first, cache.totalTokens());
    }

    @Test
    void countsOnlyNewOrReplacedMessages() {
        CountingTokenCounter counting = new CountingTokenCounter();
        MessageTokenCache cache = new MessageTokenCache(counting, "o200k_base");
        List<LlmMessage> messages = sampleMessages();
        cache.countMessages(messages);

        int callsBeforeAppend = counting.countCalls;
        messages.add(LlmMessage.ofText(LlmRole.USER, "next question"));
        int afterAppend = cache.countMessages(messages);
        assertEquals(callsBeforeAppend + 2, counting.countCalls);
        assertEquals(
                ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"), afterAppend);

        int callsBeforeReplace = counting.countCalls;
        messages.set(messages.size() - 1, LlmMessage.ofText(LlmRole.USER, "changed question"));
        int afterReplace = cache.countMessages(messages);
        assertEquals(callsBeforeReplace + 2, counting.countCalls);
        assertEquals(
                ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"), afterReplace);
    }

    @Test
    void subtractsRemovedMessagesWithoutRecountingRemainingOnes() {
        CountingTokenCounter counting = new CountingTokenCounter();
        MessageTokenCache cache = new MessageTokenCache(counting, "o200k_base");
        List<LlmMessage> messages = sampleMessages();
        cache.countMessages(messages);

        int callsBeforeRemove = counting.countCalls;
        messages.remove(2);
        messages.remove(2);
        int remaining = cache.countMessages(messages);
        assertEquals(callsBeforeRemove, counting.countCalls);
        assertEquals(
                ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"), remaining);
    }

    @Test
    void releasesTokenCountKeysForRemovedMessages() throws Exception {
        MessageTokenCache cache = new MessageTokenCache(tokenCounter, "o200k_base");
        List<LlmMessage> messages = sampleMessages();
        cache.countMessages(messages);

        LlmMessage removed = messages.remove(3);
        cache.countMessages(messages);

        Field field = MessageTokenCache.class.getDeclaredField("tokensByMessage");
        field.setAccessible(true);
        Map<?, ?> cachedCounts = (Map<?, ?>) field.get(cache);
        assertTrue(!cachedCounts.containsKey(removed));
        assertTrue(cachedCounts.size() == messages.size());
    }

    @Test
    void countsDuplicateMessageInstancesByIdentityAndOccurrence() {
        CountingTokenCounter counting = new CountingTokenCounter();
        MessageTokenCache cache = new MessageTokenCache(counting, "o200k_base");
        LlmMessage duplicated = LlmMessage.ofText(LlmRole.USER, "duplicate");
        List<LlmMessage> messages = new ArrayList<>(List.of(duplicated, duplicated));

        int both = cache.countMessages(messages);
        assertEquals(
                ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"), both);
        int callsAfterBoth = counting.countCalls;

        messages.remove(1);
        int single = cache.countMessages(messages);
        assertEquals(callsAfterBoth, counting.countCalls);
        assertEquals(
                ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"), single);
    }
}
