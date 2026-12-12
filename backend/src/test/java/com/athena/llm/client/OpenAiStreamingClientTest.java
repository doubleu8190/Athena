package com.athena.llm.client;


import com.athena.llm.enums.TokenizerEncoding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiStreamingClientTest {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private MockWebServer server;
    private OkHttpClient okHttpClient;
    private OpenAiStreamingClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        okHttpClient = new OkHttpClient.Builder().build();
        client = new OpenAiStreamingClient(okHttpClient, JacksonConfig.sharedSnakeCaseMapper());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (okHttpClient != null) {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        }
        if (server != null) {
            server.shutdown();
        }
    }

    private RuntimeModelProfile runtimeProfile() {
        return runtimeProfile(30, 120);
    }

    private RuntimeModelProfile runtimeProfile(
            int requestTimeoutSeconds, int executionTimeoutSeconds) {
        return new RuntimeModelProfile(
                "llmprof_1",
                "TestModel",
                server.url("/v1").toString(),
                "gpt-4o",
                "sk-test-secret",
                128_000,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                false,
                4096,
                requestTimeoutSeconds,
                executionTimeoutSeconds,
                4,
                0.2,
                false,
                1);
    }

    @Test
    void streamsContentReasoningToolCallsAndUsage() throws Exception {
        String sseBody =
                """
                data: {"choices":[{"delta":{"reasoning_content":"思考中..."}}]}

                data: {"choices":[{"delta":{"content":"你好，"}}]}

                data: {"choices":[{"delta":{"content":"Athena！"}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"search_","arguments":"{\\"q\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"docs","arguments":"\\"Java\\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}

                data: [DONE]
                """;

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream; charset=utf-8")
                        .setBody(sseBody));

        StringBuilder streamedText = new StringBuilder();
        StringBuilder streamedReasoning = new StringBuilder();
        AtomicReference<StreamResult> completedRef = new AtomicReference<>();
        StreamResult result =
                client.stream(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "hi")),
                                null,
                                null,
                                512,
                                null,
                                10),
                        new StreamListener() {
                            @Override
                            public void onContentDelta(String delta) {
                                streamedText.append(delta);
                            }

                            @Override
                            public void onReasoningDelta(String delta) {
                                streamedReasoning.append(delta);
                            }

                            @Override
                            public void onCompleted(StreamResult r) {
                                completedRef.set(r);
                            }
                        });

        RecordedRequest recorded = server.takeRequest();
        assertEquals("/v1/chat/completions", recorded.getPath());
        assertEquals("Bearer sk-test-secret", recorded.getHeader("Authorization"));

        assertEquals("你好，Athena！", streamedText.toString());
        assertEquals("思考中...", streamedReasoning.toString());
        assertEquals("你好，Athena！", result.content());
        assertEquals("tool_calls", result.finishReason());
        assertEquals(1, result.toolCalls().size());
        assertEquals("call_1", result.toolCalls().get(0).id());
        assertEquals("search_docs", result.toolCalls().get(0).name());
        assertEquals("{\"q\":\"Java\"}", result.toolCalls().get(0).arguments());
        assertNotNull(result.usage());
        assertTrue(result.usage().isComplete());
        assertEquals(12, result.usage().inputTokens());
        assertEquals(8, result.usage().outputTokens());
        assertEquals(20, result.usage().totalTokens());
        assertEquals(result, completedRef.get());
    }

    @Test
    void completesNonStreamingRequest() throws Exception {
        String jsonBody =
                """
                {
                  "choices": [
                    {
                      "finish_reason": "stop",
                      "message": {"role": "assistant", "content": "精简标题"}
                    }
                  ],
                  "usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14}
                }
                """;

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(jsonBody));

        CompleteResult res =
                client.complete(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "总结")),
                                null,
                                null,
                                128,
                                0.0,
                                10));

        assertEquals("精简标题", res.content());
        assertEquals("stop", res.finishReason());
        assertEquals(14, res.usage().totalTokens());
    }

    @Test
    void buffersMultilineDataEventBeforeParsingJson() {
        String sseBody =
                """
                data: {"choices":[{"delta":
                data: {"content":"多行分片"}}]}

                data: [DONE]
                """;

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(sseBody));

        StreamResult result =
                client.stream(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "hi")),
                                null,
                                null,
                                512,
                                null,
                                10),
                        null);

        assertEquals("多行分片", result.content());
    }

    @Test
    void dualTimeoutSeparationAllowsTrickleStreamExceedingReadTimeout() {
        // 每块填充 SSE 注释至 256B（大于请求体约 130B），确保 MockWebServer 读请求体与首块零阻塞
        String c1 = padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"A\"}}]}\n\n", 256);
        String c2 = padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"B\"}}]}\n\n", 256);
        String c3 = padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"C\"}}]}\n\n", 256);
        String c4 = padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"D\"}}]}\n\n", 256);
        String c5 = padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"E\"}}]}\n\n", 256);
        String done = "data: [DONE]\n\n";
        String fullBody = c1 + c2 + c3 + c4 + c5 + done;

        // readTimeout=1s，totalTimeout=10s；每块 350ms 到达，总耗时约 1.75s (> readTimeout) 仍应成功
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(fullBody)
                        .throttleBody(256, 350, TimeUnit.MILLISECONDS));

        StreamResult result =
                client.stream(
                        runtimeProfile(1, 10),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "slow")),
                                null,
                                null,
                                512,
                                null,
                                1,
                                10),
                        null);

        assertEquals("ABCDE", result.content());
    }

    @Test
    void idleGapBetweenChunksExceedingReadTimeoutThrowsLlmTimeout() {
        String chunk1 =
                padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"第一块\"}}]}\n\n", 256);
        String chunk2 =
                "data: {\"choices\":[{\"delta\":{\"content\":\"超时块\"}}]}\n\ndata: [DONE]\n\n";
        int chunk1Bytes = chunk1.getBytes(StandardCharsets.UTF_8).length;

        // 首块立即发送，随后空闲等待 2s 超过 readTimeout=1s
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(chunk1 + chunk2)
                        .throttleBody(chunk1Bytes, 2000, TimeUnit.MILLISECONDS));

        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(1, 10),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "hang")),
                                                null,
                                                null,
                                                512,
                                                null,
                                                1,
                                                10),
                                        null));

        assertEquals("llm_timeout", ex.getErrorCode());
    }

    @Test
    void realtimeCancellationThrowsLlmCancelledAndSuppressesSubsequentDeltas() {
        String chunk1 =
                padSseChunk("data: {\"choices\":[{\"delta\":{\"content\":\"块1\"}}]}\n\n", 256);
        String chunk2 = "data: {\"choices\":[{\"delta\":{\"content\":\"块2\"}}]}\n\n";
        String done = "data: [DONE]\n\n";
        int chunk1Bytes = chunk1.getBytes(StandardCharsets.UTF_8).length;

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(chunk1 + chunk2 + done)
                        .throttleBody(chunk1Bytes, 1500, TimeUnit.MILLISECONDS));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean completedCalled = new AtomicBoolean(false);
        List<String> receivedDeltas = new CopyOnWriteArrayList<>();

        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(10, 30),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "cancel")),
                                                null,
                                                null,
                                                512,
                                                null,
                                                10,
                                                30),
                                        new StreamListener() {
                                            @Override
                                            public void onContentDelta(String delta) {
                                                receivedDeltas.add(delta);
                                                // 收到第一块增量后立即触发取消信号
                                                cancelled.set(true);
                                            }

                                            @Override
                                            public void onCompleted(StreamResult result) {
                                                completedCalled.set(true);
                                            }
                                        },
                                        cancelled::get,
                                        Duration.ofMillis(40)));

        assertEquals("llm_cancelled", ex.getErrorCode());
        assertEquals(List.of("块1"), receivedDeltas);
        assertFalse(completedCalled.get());
    }

    @Test
    void mapsHttpStatus401_429_500Correctly() {
        int[] statuses = {401, 429, 500};
        String[] expectedCodes = {"llm_auth_failed", "llm_rate_limited", "llm_provider_error"};

        for (int i = 0; i < statuses.length; i++) {
            int status = statuses[i];
            String expectedCode = expectedCodes[i];

            server.enqueue(new MockResponse().setResponseCode(status).setBody("{\"error\":\"err\"}"));
            LlmClientException streamEx =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    client.stream(
                                            runtimeProfile(),
                                            new ChatCompletionRequest(
                                                    List.of(ChatMessage.ofText("user", "hi")),
                                                    null,
                                                    null,
                                                    128,
                                                    null,
                                                    10),
                                            null));
            assertEquals(expectedCode, streamEx.getErrorCode());
            assertEquals(status, streamEx.getStatusCode());

            server.enqueue(new MockResponse().setResponseCode(status).setBody("{\"error\":\"err\"}"));
            LlmClientException completeEx =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    client.complete(
                                            runtimeProfile(),
                                            new ChatCompletionRequest(
                                                    List.of(ChatMessage.ofText("user", "hi")),
                                                    null,
                                                    null,
                                                    128,
                                                    null,
                                                    10)));
            assertEquals(expectedCode, completeEx.getErrorCode());
            assertEquals(status, completeEx.getStatusCode());
        }
    }

    @Test
    void handlesInStreamErrorAndEofWithoutDoneAndToolArgLimit() {
        // 1. 流内 error 事件
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"error\":{\"message\":\"upstream failure\"}}\n\n"));
        LlmClientException errEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "err")),
                                                null,
                                                null,
                                                128,
                                                null,
                                                10),
                                        null));
        assertEquals("llm_provider_error", errEx.getErrorCode());

        // 2. 无 [DONE] 正常关闭连接
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"无DONE结束\"},\"finish_reason\":\"stop\"}]}\n\n"));
        AtomicBoolean completedWithoutDone = new AtomicBoolean(false);
        StreamResult noDoneResult =
                client.stream(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "nodone")),
                                null,
                                null,
                                128,
                                null,
                                10),
                        new StreamListener() {
                            @Override
                            public void onCompleted(StreamResult result) {
                                completedWithoutDone.set(true);
                            }
                        });
        assertEquals("无DONE结束", noDoneResult.content());
        assertEquals("stop", noDoneResult.finishReason());
        assertTrue(completedWithoutDone.get());

        // 3. Tool arguments 超出 64KB 上限
        String oversizedArgs = "a".repeat(OpenAiStreamingClient.MAX_TOOL_ARGUMENT_BYTES + 1);
        String toolLimitSse =
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_big\",\"function\":{\"name\":\"big_tool\",\"arguments\":\""
                        + oversizedArgs
                        + "\"}}]}}]}\n\n";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(toolLimitSse));
        LlmClientException limitEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "big")),
                                                null,
                                                null,
                                                128,
                                                null,
                                                10),
                                        null));
        assertEquals("llm_protocol_error", limitEx.getErrorCode());
    }

    @Test
    void doneEventCancelsEventSourceImmediatelyEvenWhenServerDelaysClose() throws Exception {
        String sseWithDone =
                padSseChunk(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"done-fast\"}}]}\n\ndata: [DONE]\n\n",
                        256);
        String trailingKeepalive = ": keepalive\n\n";
        int doneBytes = sseWithDone.getBytes(StandardCharsets.UTF_8).length;

        // 发出 [DONE] 后服务端停顿 3.2s 才继续发心跳与关闭，客户端应立即返回且底层连接立刻取消
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(sseWithDone + trailingKeepalive)
                        .throttleBody(doneBytes, 3200, TimeUnit.MILLISECONDS));

        long startNanos = System.nanoTime();
        StreamResult result =
                client.stream(
                        runtimeProfile(10, 20),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "done")),
                                null,
                                null,
                                128,
                                null,
                                10,
                                20),
                        null);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("done-fast", result.content());
        assertTrue(elapsedMs < 1500L, "收到 [DONE] 后应立即返回而非等待服务端关连接, elapsedMs=" + elapsedMs);

        // 校验 eventSource.cancel() 已被实际调用，Dispatcher 中无残留运行中的 SSE 线程
        long deadlineWait = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        while (okHttpClient.dispatcher().runningCallsCount() > 0
                && System.nanoTime() < deadlineWait) {
            Thread.sleep(10);
        }
        assertEquals(0, okHttpClient.dispatcher().runningCallsCount());
    }

    @Test
    void doesNotFollow302RedirectAndThrowsLlmProviderError() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", server.url("/v1/redirected").toString()));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"leaked\"}}]}\n\ndata: [DONE]\n\n"));

        LlmClientException streamEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "redir")),
                                                null,
                                                null,
                                                128,
                                                null,
                                                10),
                                        null));
        assertEquals("llm_provider_error", streamEx.getErrorCode());
        assertEquals(302, streamEx.getStatusCode());
        assertEquals(1, server.getRequestCount());

        // 验证非流式 complete() 同样禁止跟随 302
        server = replaceWithCleanQueue(server);
        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", server.url("/v1/redirected").toString()));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"leaked\"}}]}"));
        LlmClientException completeEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.complete(
                                        runtimeProfile(),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "redir")),
                                                null,
                                                null,
                                                128,
                                                null,
                                                10)));
        assertEquals("llm_provider_error", completeEx.getErrorCode());
        assertEquals(302, completeEx.getStatusCode());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void continuousSlowStreamExceedingTotalTimeoutAbortsPromptlyAtTotalTimeout() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            body.append(
                    padSseChunk(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n", 256));
        }
        body.append("data: [DONE]\n\n");

        // readTimeout=5s, totalTimeout=1s；每 250ms 发送一块（不会触发 readTimeout），应严格在约 1s 时由 totalTimeout 打断
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(body.toString())
                        .throttleBody(256, 250, TimeUnit.MILLISECONDS));

        long startNanos = System.nanoTime();
        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(5, 1),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "slow-total")),
                                                null,
                                                null,
                                                512,
                                                null,
                                                5,
                                                1),
                                        null));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("llm_timeout", ex.getErrorCode());
        assertTrue(
                elapsedMs < 2000L,
                "总超时应按 totalTimeoutSec=1s 严格触发而不应被放宽, elapsedMs=" + elapsedMs);
    }

    @Test
    void preHeaderCancellationThrowsLlmCancelledWithoutWaitingForHeaders() {
        server.enqueue(
                new MockResponse()
                        .setHeadersDelay(2500, TimeUnit.MILLISECONDS)
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"late\"}}]}\n\ndata: [DONE]\n\n"));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        Thread canceller =
                new Thread(
                        () -> {
                            try {
                                Thread.sleep(100);
                                cancelled.set(true);
                            } catch (InterruptedException ignored) {
                            }
                        });
        canceller.start();

        long startNanos = System.nanoTime();
        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(10, 10),
                                        new ChatCompletionRequest(
                                                List.of(ChatMessage.ofText("user", "slow-header")),
                                                null,
                                                null,
                                                512,
                                                null,
                                                10,
                                                10),
                                        null,
                                        cancelled::get,
                                        Duration.ofMillis(25)));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("llm_cancelled", ex.getErrorCode());
        assertTrue(
                elapsedMs < 1500L,
                "首包响应头返回前取消应立即中断请求而不等待 2.5s 响应头, elapsedMs=" + elapsedMs);
    }

    @Test
    void streamFallsBackToDeltaReasoningField() {
        String sseBody =
                """
                data: {"choices":[{"delta":{"reasoning":"thought"}}]}

                data: {"choices":[{"delta":{"content":"answer"},"finish_reason":"stop"}]}

                data: [DONE]
                """;
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(sseBody));

        List<String> reasoningDeltas = new CopyOnWriteArrayList<>();
        StreamResult result =
                client.stream(
                        runtimeProfile(),
                        new ChatCompletionRequest(
                                List.of(ChatMessage.ofText("user", "hi")),
                                null,
                                null,
                                512,
                                null,
                                10),
                        new StreamListener() {
                            @Override
                            public void onReasoningDelta(String delta) {
                                reasoningDeltas.add(delta);
                            }
                        });

        assertEquals(List.of("thought"), reasoningDeltas);
        assertEquals("thought", result.reasoningContent());
        assertEquals("answer", result.content());
    }

    @Test
    void passesParallelToolCallsOnlyWhenEnabledAndToolsPresent() throws Exception {
        String sseBody =
                """
                data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}

                data: [DONE]
                """;
        List<Map<String, Object>> tools =
                List.of(Map.of("type", "function", "function", Map.of("name", "ping", "parameters", Map.of("type", "object"))));

        // 1. parallelToolCalls=true 且存在 tools 时下发 parallel_tool_calls: true
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(sseBody));
        client.stream(
                runtimeProfile(),
                new ChatCompletionRequest(
                        List.of(ChatMessage.ofText("user", "hi")),
                        tools,
                        "auto",
                        128,
                        0.0,
                        10,
                        30,
                        null,
                        null,
                        Boolean.TRUE),
                null);
        RecordedRequest enabledReq = server.takeRequest();
        JsonNode enabledBody = JSON_MAPPER.readTree(enabledReq.getBody().readUtf8());
        assertTrue(enabledBody.path("parallel_tool_calls").asBoolean());

        // 2. parallelToolCalls=null/false 时不下发 parallel_tool_calls
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(sseBody));
        client.stream(
                runtimeProfile(),
                new ChatCompletionRequest(
                        List.of(ChatMessage.ofText("user", "hi")),
                        tools,
                        "auto",
                        128,
                        0.0,
                        10,
                        30,
                        null,
                        null,
                        Boolean.FALSE),
                null);
        RecordedRequest disabledReq = server.takeRequest();
        JsonNode disabledBody = JSON_MAPPER.readTree(disabledReq.getBody().readUtf8());
        assertFalse(disabledBody.has("parallel_tool_calls"));
    }

    private static MockWebServer replaceWithCleanQueue(MockWebServer oldServer) {
        try {
            oldServer.shutdown();
            MockWebServer fresh = new MockWebServer();
            fresh.start();
            return fresh;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String padSseChunk(String sseEvent, int targetBytes) {
        int current = sseEvent.getBytes(StandardCharsets.UTF_8).length;
        if (current >= targetBytes) {
            return sseEvent;
        }
        int padNeeded = targetBytes - current;
        if (padNeeded < 3) {
            return sseEvent;
        }
        String comment = ":" + " ".repeat(padNeeded - 2) + "\n";
        return comment + sseEvent;
    }
}
