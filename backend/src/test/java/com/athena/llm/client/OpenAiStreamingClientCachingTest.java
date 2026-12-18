package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.openai.core.JsonValue;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.completions.CompletionUsage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenAiStreamingClientCachingTest {

    @Test
    void buildParamsPassesPromptCacheKeyOnlyWhenPresent() {
        RuntimeModelProfile profile = new RuntimeModelProfile(
                "mp_test",
                "TestModel",
                "https://api.example.com/v1",
                "gpt-4o",
                "test-key",
                128_000,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                false,
                4_096,
                30,
                120,
                4,
                0.2,
                false,
                1);

        ChatCompletionRequest withKey = new ChatCompletionRequest(
                List.of(ChatMessage.ofText("user", "hello")),
                null,
                null,
                256,
                null,
                30,
                60,
                null,
                null,
                null,
                null,
                "  athena-main-v1  ");
        ChatCompletionCreateParams paramsWithKey = OpenAiStreamingClient.buildParams(profile, withKey, false);
        assertEquals(
                JsonValue.from("athena-main-v1"),
                paramsWithKey._additionalBodyProperties().get("prompt_cache_key"));

        ChatCompletionRequest withoutKey = new ChatCompletionRequest(
                List.of(ChatMessage.ofText("user", "hello")),
                null,
                null,
                256,
                null,
                30,
                60);
        ChatCompletionCreateParams paramsWithoutKey = OpenAiStreamingClient.buildParams(profile, withoutKey, false);
        assertFalse(paramsWithoutKey._additionalBodyProperties().containsKey("prompt_cache_key"));
    }

    @Test
    void parseUsageExtractsCachedInputTokensSafely() {
        CompletionUsage withCached = CompletionUsage.builder()
                .promptTokens(120)
                .completionTokens(30)
                .totalTokens(150)
                .putAdditionalProperty("prompt_tokens_details", JsonValue.from(Map.of("cached_tokens", 96)))
                .build();
        UsageInfo parsed = OpenAiStreamingClient.parseUsage(withCached);
        assertEquals(120, parsed.inputTokens());
        assertEquals(30, parsed.outputTokens());
        assertEquals(150, parsed.totalTokens());
        assertEquals(96, parsed.cachedInputTokens());

        CompletionUsage withoutCached = CompletionUsage.builder()
                .promptTokens(80)
                .completionTokens(20)
                .totalTokens(100)
                .build();
        UsageInfo parsedNoCache = OpenAiStreamingClient.parseUsage(withoutCached);
        assertNull(parsedNoCache.cachedInputTokens());
    }
}
