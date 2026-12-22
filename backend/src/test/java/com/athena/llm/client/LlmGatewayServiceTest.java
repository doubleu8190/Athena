package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.StandardAnthropicDriver;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class LlmGatewayServiceTest {

    @Test
    void routesByDriverKeyAndProtocolWithExpectedAuthHeaders() throws Exception {
        AtomicReference<String> lastPath = new AtomicReference<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastApiKey = new AtomicReference<>();
        AtomicReference<String> lastVersion = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastApiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            lastVersion.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            String path = exchange.getRequestURI().getPath();
            String body = path.contains("/messages")
                    ? """
                      {"id":"msg_1","type":"message","role":"assistant","content":[{"type":"text","text":"from-anthropic"}],"model":"claude-3-5-sonnet","stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5}}
                      """
                    : """
                      {"id":"chatcmpl_1","object":"chat.completion","created":1700000000,"model":"gpt-4o","choices":[{"index":0,"message":{"role":"assistant","content":"from-openai"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
                      """;
            sendJson(exchange, 200, body);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            LlmClient gateway = LlmGatewayTestFactory.createGateway(new OkHttpClient(), LlmProperties.defaults());
            LlmRequest req = LlmRequest.builder()
                    .messages(List.of(LlmMessage.ofText(LlmRole.USER, "ping")))
                    .maxTokens(32)
                    .timeoutSeconds(10)
                    .totalTimeoutSeconds(10)
                    .build();

            RuntimeModelProfile openAiProfile = profile(
                    "mp_oai", StandardOpenAiDriver.DRIVER_KEY, LlmProtocol.CHAT_COMPLETIONS,
                    baseUrl + "/v1", "gpt-4o", "sk-openai-key", 2);
            LlmCompleteResult openAiResult = gateway.complete(openAiProfile, req);
            assertEquals("from-openai", openAiResult.content());
            assertEquals("/v1/chat/completions", lastPath.get());
            assertEquals("Bearer sk-openai-key", lastAuth.get());
            assertEquals(null, lastApiKey.get());

            RuntimeModelProfile anthropicProfile = profile(
                    "mp_ant", StandardAnthropicDriver.DRIVER_KEY, LlmProtocol.ANTHROPIC_MESSAGES,
                    baseUrl, "claude-3-5-sonnet", "sk-ant-key", 2);
            LlmCompleteResult anthropicResult = gateway.complete(anthropicProfile, req);
            assertEquals("from-anthropic", anthropicResult.content());
            assertEquals("/v1/messages", lastPath.get());
            assertEquals(null, lastAuth.get());
            assertEquals("sk-ant-key", lastApiKey.get());
            assertEquals(StandardAnthropicDriver.ANTHROPIC_VERSION, lastVersion.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unregisteredDriverThrowsProviderError() {
        LlmClient gateway = LlmGatewayTestFactory.createGateway(new OkHttpClient(), LlmProperties.defaults());
        RuntimeModelProfile unknownProfile = profile(
                "mp_unknown", "unknown_driver", LlmProtocol.CHAT_COMPLETIONS,
                "http://127.0.0.1:9/v1", "gpt-4o", "sk-key", 2);
        LlmRequest req = LlmRequest.builder()
                .messages(List.of(LlmMessage.ofText(LlmRole.USER, "ping")))
                .build();

        LlmClientException completeEx = assertThrows(
                LlmClientException.class, () -> gateway.complete(unknownProfile, req));
        assertEquals("llm_provider_error", completeEx.getErrorCode());

        LlmClientException streamEx = assertThrows(
                LlmClientException.class, () -> gateway.stream(unknownProfile, req, new LlmStreamListener() {}));
        assertEquals("llm_provider_error", streamEx.getErrorCode());
    }

    @Test
    void enforcesPerModelConcurrencyRateLimit() throws Exception {
        CountDownLatch enteredFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            enteredFirst.countDown();
            try {
                releaseFirst.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            sendJson(exchange, 200, """
                    {"id":"chatcmpl_1","object":"chat.completion","created":1700000000,"model":"gpt-4o","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                    """);
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            LlmProperties props = TestProperties.llm()
                    .maxConcurrentPerModel(1)
                    .maxConcurrentBackground(2)
                    .rateLimitAcquireTimeoutMillis(120L)
                    .build();
            LlmClient gateway = LlmGatewayTestFactory.createGateway(new OkHttpClient(), props);
            RuntimeModelProfile limitedProfile = profile(
                    "mp_limited", StandardOpenAiDriver.DRIVER_KEY, LlmProtocol.CHAT_COMPLETIONS,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "gpt-4o", "sk-key", 1);
            LlmRequest req = LlmRequest.builder()
                    .messages(List.of(LlmMessage.ofText(LlmRole.USER, "ping")))
                    .timeoutSeconds(10)
                    .totalTimeoutSeconds(10)
                    .build();

            Future<LlmCompleteResult> first = executor.submit(() -> gateway.complete(limitedProfile, req));
            assertTrue(enteredFirst.await(3, TimeUnit.SECONDS));

            LlmClientException limitedEx = assertThrows(
                    LlmClientException.class, () -> gateway.complete(limitedProfile, req));
            assertEquals("llm_rate_limited", limitedEx.getErrorCode());

            releaseFirst.countDown();
            assertEquals("ok", first.get(5, TimeUnit.SECONDS).content());
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
            server.stop(0);
        }
    }

    private static RuntimeModelProfile profile(
            String id,
            String driverKey,
            LlmProtocol protocol,
            String baseUrl,
            String model,
            String apiKey,
            int maxConcurrency) {
        return new RuntimeModelProfile(
                id,
                "prov_1",
                driverKey,
                protocol,
                "Test Model",
                baseUrl,
                model,
                apiKey,
                128_000,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                false,
                4_096,
                10,
                10,
                maxConcurrency,
                null,
                null,
                false,
                1);
    }

    private static void sendJson(
            com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
