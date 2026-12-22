package com.athena.llm.provider.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.models.messages.MessageCreateParams;
import com.athena.llm.client.LlmClientException;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmJsonSchemaFormat;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmStreamWatchdog;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.ProviderAuthScheme;
import com.athena.llm.provider.SafePublicDns;
import com.athena.llm.provider.StandardAnthropicDriver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnthropicMessagesAdapterTest {

    private HttpServer server;
    private String baseUrl;
    private AnthropicMessagesAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http:" + "//127.0.0.1:" + server.getAddress().getPort();
        adapter = new AnthropicMessagesAdapter(
                new OkHttpClient(),
                SafePublicDns.forTestingAllowLocalhost(),
                new LlmStreamWatchdog(),
                new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void normalizeBaseUrl_stripsTrailingSlashAndV1() {
        assertEquals(
                StandardAnthropicDriver.DEFAULT_BASE_URL,
                AnthropicMessagesAdapter.normalizeBaseUrl(null));
        assertEquals(
                baseUrl,
                AnthropicMessagesAdapter.normalizeBaseUrl(baseUrl + "/v1///"));
        assertEquals(
                baseUrl + "/anthropic",
                AnthropicMessagesAdapter.normalizeBaseUrl(baseUrl + "/anthropic/"));
    }

    @Test
    void rewriteAuthAndHeaders_switchesSchemeAndDropsProtectedHeaders() {
        Request original = new Request.Builder()
                .url(baseUrl + "/v1/messages")
                .header("Authorization", "Bearer old")
                .header("x-api-key", "old-key")
                .build();

        Request bearer = AnthropicMessagesAdapter.rewriteAuthAndHeaders(
                original,
                ProviderAuthScheme.BEARER_TOKEN,
                "tok-1",
                Map.of(
                        "x-api-key", "spoof",
                        "anthropic-version", "9999-01-01",
                        "x-opencode-session", "sess-1"));
        assertEquals("Bearer tok-1", bearer.header("Authorization"));
        assertNull(bearer.header("x-api-key"));
        assertEquals("sess-1", bearer.header("x-opencode-session"));
        assertNull(bearer.header("anthropic-version"));
    }

    @Test
    void buildParams_hoistsSystemInsertsLeadingUserAndNormalizesTools() {
        RuntimeModelProfile runtime = runtime(baseUrl);
        LlmRequest request = LlmRequest.builder()
                .messages(List.of(
                        LlmMessage.ofText(LlmRole.SYSTEM, "Rule 1"),
                        LlmMessage.ofText(LlmRole.SYSTEM, "Rule 2"),
                        LlmMessage.ofAssistantToolCalls(
                                "thinking",
                                List.of(new LlmToolCall("call_1", "lookup", "{\"q\":\"hi\"}"))),
                        LlmMessage.ofToolResult("call_1", "ok"),
                        LlmMessage.ofToolResult("orphan_call", "orphan result")))
                .tools(List.of(new LlmToolDefinition(
                        "lookup",
                        "Search docs",
                        Map.of("type", "object", "properties", Map.of("q", Map.of("type", "string"))))))
                .toolChoice(LlmToolChoice.REQUIRED)
                .parallelToolCalls(false)
                .responseFormat(new LlmJsonSchemaFormat(
                        "answer", Map.of("type", "object"), true))
                .temperature(1.8)
                .build();

        MessageCreateParams params = adapter.buildParams(runtime, request);
        assertEquals("claude-sonnet-4", params.model().asString());
        assertEquals(1024L, params.maxTokens());
        assertTrue(params.system().isPresent());
        // Leading user inserted before assistant turn -> 3 turns: user, assistant, user
        assertEquals(3, params.messages().size());
        assertTrue(params.tools().isPresent());
        assertEquals(1, params.tools().get().size());
        assertTrue(params.toolChoice().isPresent());
        Number temp = (Number) params._additionalBodyProperties()
                .get("temperature")
                .asNumber()
                .orElseThrow();
        assertEquals(1.0, temp.doubleValue());
    }

    @Test
    void complete_parsesTextUsageAndHeaders() {
        AtomicReference<String> seenKey = new AtomicReference<>();
        AtomicReference<String> seenVersion = new AtomicReference<>();
        AtomicReference<String> seenSession = new AtomicReference<>();

        server.createContext("/v1/messages", exchange -> {
            seenKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            seenVersion.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            seenSession.set(exchange.getRequestHeaders().getFirst("x-opencode-session"));
            String body = """
                    {
                      "id": "msg_1",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-sonnet-4",
                      "content": [{"type": "text", "text": "Hello from Anthropic"}],
                      "stop_reason": "end_turn",
                      "usage": {
                        "input_tokens": 10,
                        "cache_creation_input_tokens": 5,
                        "cache_read_input_tokens": 20,
                        "output_tokens": 7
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
                ProviderAuthScheme.X_API_KEY,
                Map.of("x-opencode-session", "sess-abc"),
                10);

        assertEquals("sk-ant-test", seenKey.get());
        assertEquals(StandardAnthropicDriver.ANTHROPIC_VERSION, seenVersion.get());
        assertEquals("sess-abc", seenSession.get());
        assertEquals("Hello from Anthropic", result.content());
        assertEquals(LlmFinishReason.STOP, result.finishReason());
        assertEquals(35, result.usage().inputTokens());
        assertEquals(7, result.usage().outputTokens());
        assertEquals(42, result.usage().totalTokens());
        assertEquals(20, result.usage().cachedInputTokens());
    }

    @Test
    void stream_accumulatesTextThinkingToolCallsAndUsage() {
        server.createContext("/v1/messages", exchange -> {
            String sse = """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":12,"output_tokens":1}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"plan"}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Hi "}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"there"}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"tu_1","name":"get_weather","input":{}}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\\"city\\":\\"LA\\"}"}}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":15}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """;
            writeResponse(exchange, 200, "text/event-stream", sse);
        });

        List<String> contentChunks = new ArrayList<>();
        List<String> reasoningChunks = new ArrayList<>();
        LlmStreamListener listener = new LlmStreamListener() {
            @Override
            public void onContentDelta(String delta) {
                contentChunks.add(delta);
            }

            @Override
            public void onReasoningDelta(String delta) {
                reasoningChunks.add(delta);
            }
        };

        LlmStreamResult result = adapter.stream(
                runtime(baseUrl),
                LlmRequest.builder()
                        .messages(List.of(LlmMessage.ofText(LlmRole.USER, "Weather?")))
                        .build(),
                listener,
                ProviderAuthScheme.X_API_KEY,
                Map.of(),
                10,
                10,
                () -> false,
                Duration.ofMillis(50));

        assertEquals("Hi there", result.content());
        assertEquals(List.of("Hi ", "there"), contentChunks);
        assertEquals("plan", result.reasoningContent());
        assertEquals(List.of("plan"), reasoningChunks);
        assertEquals(LlmFinishReason.TOOL_CALLS, result.finishReason());
        assertEquals(1, result.toolCalls().size());
        assertEquals("tu_1", result.toolCalls().get(0).id());
        assertEquals("get_weather", result.toolCalls().get(0).name());
        assertEquals("{\"city\":\"LA\"}", result.toolCalls().get(0).argumentsJson());
        assertEquals(12, result.usage().inputTokens());
        assertEquals(15, result.usage().outputTokens());
    }

    @Test
    void complete_maps401ToAuthFailed() {
        server.createContext("/v1/messages", exchange ->
                writeResponse(exchange, 401, "application/json", "{\"error\":{\"type\":\"authentication_error\",\"message\":\"bad key\"}}"));

        LlmClientException ex = assertThrows(
                LlmClientException.class,
                () -> adapter.complete(
                        runtime(baseUrl),
                        LlmRequest.builder()
                                .messages(List.of(LlmMessage.ofText(LlmRole.USER, "Hi")))
                                .build(),
                        ProviderAuthScheme.X_API_KEY,
                        Map.of(),
                        10));
        assertEquals("llm_auth_failed", ex.getErrorCode());
        assertEquals(401, ex.getStatusCode());
    }

    private static RuntimeModelProfile runtime(String url) {
        return new RuntimeModelProfile(
                "prof_1",
                "prov_1",
                StandardAnthropicDriver.DRIVER_KEY,
                LlmProtocol.ANTHROPIC_MESSAGES,
                "Claude",
                url,
                "claude-sonnet-4",
                "sk-ant-test",
                200000,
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
