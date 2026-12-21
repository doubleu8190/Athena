package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.llm.provider.protocol.OpenAiChatCompletionsAdapter;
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
                "prov_test",
                StandardOpenAiDriver.DRIVER_KEY,
                LlmProtocol.CHAT_COMPLETIONS,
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
                null,
                0.2,
                false,
                1);

        LlmRequest withKey = LlmRequest.builder()
                .messages(List.of(LlmMessage.ofText(LlmRole.USER, "hello")))
                .maxTokens(256)
                .timeoutSeconds(30)
                .totalTimeoutSeconds(60)
                .promptCacheKey("  athena-main-v1  ")
                .build();
        ChatCompletionCreateParams paramsWithKey =
                OpenAiChatCompletionsAdapter.buildParams(profile, withKey, false);
        assertEquals(
                JsonValue.from("athena-main-v1"),
                paramsWithKey._additionalBodyProperties().get("prompt_cache_key"));

        LlmRequest withoutKey = LlmRequest.builder()
                .messages(List.of(LlmMessage.ofText(LlmRole.USER, "hello")))
                .maxTokens(256)
                .timeoutSeconds(30)
                .totalTimeoutSeconds(60)
                .build();
        ChatCompletionCreateParams paramsWithoutKey =
                OpenAiChatCompletionsAdapter.buildParams(profile, withoutKey, false);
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
        LlmUsage parsed = OpenAiChatCompletionsAdapter.parseUsage(withCached);
        assertEquals(120, parsed.inputTokens());
        assertEquals(30, parsed.outputTokens());
        assertEquals(150, parsed.totalTokens());
        assertEquals(96, parsed.cachedInputTokens());

        CompletionUsage withoutCached = CompletionUsage.builder()
                .promptTokens(80)
                .completionTokens(20)
                .totalTokens(100)
                .build();
        LlmUsage parsedNoCache = OpenAiChatCompletionsAdapter.parseUsage(withoutCached);
        assertNull(parsedNoCache.cachedInputTokens());
    }
}
