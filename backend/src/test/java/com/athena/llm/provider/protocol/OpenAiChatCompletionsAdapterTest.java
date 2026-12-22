package com.athena.llm.provider.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.llm.client.LlmClientException;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmStreamWatchdog;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.ProviderAuthScheme;
import com.athena.llm.provider.SafePublicDns;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiChatCompletionsAdapterTest {

    private HttpServer server;
    private String baseUrl;
    private OpenAiChatCompletionsAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http:" + "//127.0.0.1:" + server.getAddress().getPort() + "/v1";
        adapter = new OpenAiChatCompletionsAdapter(
                new OkHttpClient(),
                SafePublicDns.forTestingAllowLocalhost(),
                new LlmStreamWatchdog());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void rewriteAuthAndHeaders_switchesSchemeAndStripsProtectedHeaders() {
        Request original = new Request.Builder()
                .url(baseUrl + "/chat/completions")
                .header("Authorization", "Bearer old")
                .build();

        Request xApiKey = OpenAiChatCompletionsAdapter.rewriteAuthAndHeaders(
                original,
                ProviderAuthScheme.X_API_KEY,
                "k-1",
                Map.of("Authorization", "Bearer spoof", "x-opencode-session", "s-1"));
        assertNull(xApiKey.header("Authorization"));
        assertEquals("k-1", xApiKey.header("x-api-key"));
        assertEquals("s-1", xApiKey.header("x-opencode-session"));
    }

    @Test
    void complete_parsesContentFinishReasonAndCachedTokens() {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = """
                    {
                      "id": "chatcmpl-1",
                      "object": "chat.completion",
                      "created": 1700000000,
                      "model": "gpt-4o",
                      "choices": [
                        {
                          "index": 0,
                          "message": {"role": "assistant", "content": "Hello OpenAI"},
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {
                        "prompt_tokens": 100,
                        "completion_tokens": 20,
                        "total_tokens": 120,
                        "prompt_tokens_details": {"cached_tokens": 60}
                      }
                    }
                    """;
            writeResponse(exchange, 200, "application/json", body);
        });

        LlmCompleteResult result = adapter.complete(
                runtime(baseUrl),
                LlmRequest.builder()
                        .messages(List.of(LlmMessage.ofText(LlmRole.USER, "Hi")))
                        .build(),
                ProviderAuthScheme.BEARER_TOKEN,
                Map.of(),
                10);

        assertEquals("Bearer sk-openai-test", seenAuth.get());
        assertEquals("Hello OpenAI", result.content());
        assertEquals(LlmFinishReason.STOP, result.finishReason());
        assertEquals(100, result.usage().inputTokens());
        assertEquals(20, result.usage().outputTokens());
        assertEquals(60, result.usage().cachedInputTokens());
    }

    @Test
    void stream_accumulatesReasoningContentToolCallsAndUsage() {
        server.createContext("/v1/chat/completions", exchange -> {
            String sse = """
                    data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"reasoning_content":"think"},"finish_reason":null}]}

                    data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":null}]}

                    data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{\\"a\\":1}"}}]},"finish_reason":"tool_calls"}]}

                    data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

                    data: [DONE]

                    """;
            writeResponse(exchange, 200, "text/event-stream", sse);
        });

        LlmStreamResult result = adapter.stream(
                runtime(baseUrl),
                LlmRequest.builder()
                        .messages(List.of(LlmMessage.ofText(LlmRole.USER, "Go")))
                        .build(),
                new LlmStreamListener() {
                },
                ProviderAuthScheme.BEARER_TOKEN,
                Map.of(),
                10,
                10,
                () -> false,
                Duration.ofMillis(50));

        assertEquals("think", result.reasoningContent());
        assertEquals("ok", result.content());
        assertEquals(LlmFinishReason.TOOL_CALLS, result.finishReason());
        assertEquals(1, result.toolCalls().size());
        assertEquals("call_1", result.toolCalls().get(0).id());
        assertEquals("lookup", result.toolCalls().get(0).name());
        assertEquals("{\"a\":1}", result.toolCalls().get(0).argumentsJson());
        assertEquals(15, result.usage().totalTokens());
    }

    @Test
    void complete_maps429ToRateLimited() {
        server.createContext("/v1/chat/completions", exchange ->
                writeResponse(exchange, 429, "application/json", "{\"error\":{\"message\":\"rate limited\"}}"));

        LlmClientException ex = assertThrows(
                LlmClientException.class,
                () -> adapter.complete(
                        runtime(baseUrl),
                        LlmRequest.builder()
                                .messages(List.of(LlmMessage.ofText(LlmRole.USER, "Hi")))
                                .build(),
                        ProviderAuthScheme.BEARER_TOKEN,
                        Map.of(),
                        10));
        assertEquals("llm_rate_limited", ex.getErrorCode());
        assertEquals(429, ex.getStatusCode());
    }

    private static RuntimeModelProfile runtime(String url) {
        return new RuntimeModelProfile(
                "prof_1",
                "prov_1",
                StandardOpenAiDriver.DRIVER_KEY,
                LlmProtocol.CHAT_COMPLETIONS,
                "GPT-4o",
                url,
                "gpt-4o",
                "sk-openai-test",
                128000,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                true,
                1024,
                30,
                60,
                4,
                null,
                null,
                true,
                1);
    }

    private static void writeResponse(
            HttpExchange exchange,
            int status,
            String contentType,
            String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
