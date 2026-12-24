package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.TestProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunExecutionControlRegistry;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.llm.provider.protocol.OpenAiChatCompletionsAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiStreamingClientTest {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private record CapturedRequest(String path, String authorization, String body) {}

    private HttpServer server;
    private BlockingQueue<ExchangeHandler> handlers;
    private BlockingQueue<CapturedRequest> capturedRequests;
    private AtomicInteger requestCount;
    private OkHttpClient okHttpClient;
    private LlmClient client;

    @BeforeEach
    void setUp() throws Exception {
        handlers = new LinkedBlockingQueue<>();
        capturedRequests = new LinkedBlockingQueue<>();
        requestCount = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext(
                "/",
                exchange -> {
                    requestCount.incrementAndGet();
                    String path = exchange.getRequestURI().getPath();
                    String auth = exchange.getRequestHeaders().getFirst("Authorization");
                    String body =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    capturedRequests.add(new CapturedRequest(path, auth, body));
                    ExchangeHandler handler = handlers.poll();
                    if (handler == null) {
                        byte[] err = "{\"error\":\"no handler\"}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(500, err.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(err);
                        }
                        return;
                    }
                    try {
                        handler.handle(exchange);
                    } catch (IOException ignored) {
                        // 客户端主动取消或超时断开连接属于预期行为
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        okHttpClient = new OkHttpClient.Builder().build();
        client = LlmGatewayTestFactory.createGateway(okHttpClient, LlmProperties.defaults());
    }

    @AfterEach
    void tearDown() {
        if (okHttpClient != null) {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/v1";
    }

    private void enqueueText(int statusCode, String contentType, String body) {
        handlers.add(
                exchange -> {
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    if (contentType != null) {
                        exchange.getResponseHeaders().add("Content-Type", contentType);
                    }
                    exchange.sendResponseHeaders(statusCode, bytes.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                });
    }

    private RuntimeModelProfile runtimeProfile() {
        return runtimeProfile(30, 120);
    }

    private RuntimeModelProfile runtimeProfile(
            int requestTimeoutSeconds, int executionTimeoutSeconds) {
        return runtimeProfile(
                "llmprof_1", "TestModel", requestTimeoutSeconds, executionTimeoutSeconds, 4, null);
    }

    private RuntimeModelProfile runtimeProfile(
            String id,
            String name,
            int requestTimeoutSeconds,
            int executionTimeoutSeconds,
            int maxConcurrency,
            Integer maxRpm) {
        return new RuntimeModelProfile(
                id,
                "llmprov_1",
                StandardOpenAiDriver.DRIVER_KEY,
                LlmProtocol.CHAT_COMPLETIONS,
                name,
                baseUrl(),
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
                maxConcurrency,
                maxRpm,
                0.2,
                false,
                1);
    }

    private static LlmRequest simpleRequest(String text, int maxTokens, int timeoutSec, Integer totalTimeoutSec) {
        return LlmRequest.builder()
                .messages(List.of(LlmMessage.ofText(LlmRole.USER, text)))
                .maxTokens(maxTokens)
                .timeoutSeconds(timeoutSec)
                .totalTimeoutSeconds(totalTimeoutSec)
                .build();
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
        enqueueText(200, "text/event-stream; charset=utf-8", sseBody);

        StringBuilder streamedText = new StringBuilder();
        StringBuilder streamedReasoning = new StringBuilder();
        AtomicReference<LlmStreamResult> completedRef = new AtomicReference<>();
        LlmStreamResult result =
                client.stream(
                        runtimeProfile(),
                        simpleRequest("hi", 512, 10, null),
                        new LlmStreamListener() {
                            @Override
                            public void onContentDelta(String delta) {
                                streamedText.append(delta);
                            }

                            @Override
                            public void onReasoningDelta(String delta) {
                                streamedReasoning.append(delta);
                            }

                            @Override
                            public void onCompleted(LlmStreamResult r) {
                                completedRef.set(r);
                            }
                        });

        CapturedRequest recorded = capturedRequests.poll(2, TimeUnit.SECONDS);
        assertNotNull(recorded);
        assertEquals("/v1/chat/completions", recorded.path());
        assertEquals("Bearer sk-test-secret", recorded.authorization());

        assertEquals("你好，Athena！", streamedText.toString());
        assertEquals("思考中...", streamedReasoning.toString());
        assertEquals("你好，Athena！", result.content());
        assertEquals(LlmFinishReason.TOOL_CALLS, result.finishReason());
        assertEquals(1, result.toolCalls().size());
        assertEquals("call_1", result.toolCalls().get(0).id());
        assertEquals("search_docs", result.toolCalls().get(0).name());
        assertEquals("{\"q\":\"Java\"}", result.toolCalls().get(0).argumentsJson());
        assertNotNull(result.usage());
        assertTrue(result.usage().isComplete());
        assertEquals(12, result.usage().inputTokens());
        assertEquals(8, result.usage().outputTokens());
        assertEquals(20, result.usage().totalTokens());
        assertEquals(result, completedRef.get());
    }

    @Test
    void completesNonStreamingRequest() {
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
        enqueueText(200, "application/json", jsonBody);

        LlmCompleteResult res =
                client.complete(
                        runtimeProfile(),
                        LlmRequest.builder()
                                .messages(List.of(LlmMessage.ofText(LlmRole.USER, "总结")))
                                .maxTokens(128)
                                .temperature(0.0)
                                .timeoutSeconds(10)
                                .build());

        assertEquals("精简标题", res.content());
        assertEquals(LlmFinishReason.STOP, res.finishReason());
        assertEquals(14, res.usage().totalTokens());
        assertEquals(Duration.ofSeconds(1), client.getCancelPollInterval());
    }

    @Test
    void buffersMultilineDataEventBeforeParsingJson() {
        String sseBody =
                """
                data: {"choices":[{"delta":
                data: {"content":"多行分片"}}]}

                data: [DONE]
                """;
        enqueueText(200, "text/event-stream", sseBody);

        LlmStreamResult result =
                client.stream(runtimeProfile(), simpleRequest("hi", 512, 10, null), null);

        assertEquals("多行分片", result.content());
    }

    @Test
    void dualTimeoutSeparationAllowsTrickleStreamExceedingReadTimeout() {
        List<String> chunks =
                List.of(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"A\"}}]}\n\n",
                        "data: {\"choices\":[{\"delta\":{\"content\":\"B\"}}]}\n\n",
                        "data: {\"choices\":[{\"delta\":{\"content\":\"C\"}}]}\n\n",
                        "data: {\"choices\":[{\"delta\":{\"content\":\"D\"}}]}\n\n",
                        "data: {\"choices\":[{\"delta\":{\"content\":\"E\"}}]}\n\n",
                        "data: [DONE]\n\n");

        // readTimeout=1s，totalTimeout=10s；每块 350ms 到达，总耗时约 1.75s (> readTimeout) 仍应成功
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        for (String chunk : chunks) {
                            out.write(chunk.getBytes(StandardCharsets.UTF_8));
                            out.flush();
                            sleepQuietly(350);
                        }
                    }
                });

        LlmStreamResult result =
                client.stream(runtimeProfile(1, 10), simpleRequest("slow", 512, 1, 10), null);

        assertEquals("ABCDE", result.content());
    }

    @Test
    void idleGapBetweenChunksExceedingReadTimeoutThrowsLlmTimeout() {
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"第一块\"}}]}\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        sleepQuietly(2000);
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"超时块\"}}]}\n\ndata: [DONE]\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });

        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(1, 10),
                                        simpleRequest("hang", 512, 1, 10),
                                        null));

        assertEquals("llm_timeout", ex.getErrorCode());
    }

    @Test
    void realtimeCancellationThrowsLlmCancelledAndSuppressesSubsequentDeltas() {
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"块1\"}}]}\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        sleepQuietly(1500);
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"块2\"}}]}\n\ndata: [DONE]\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });

        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        RunEntity run = new RunEntity();
        run.setId("run_stream_cancel");
        run.setExecutionEpoch(1L);
        ExecutionControl control = registry.register(run, null);
        AtomicBoolean completedCalled = new AtomicBoolean(false);
        List<String> receivedDeltas = new CopyOnWriteArrayList<>();

        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(10, 30),
                                        simpleRequest("cancel", 512, 10, 30),
                                        new LlmStreamListener() {
                                            @Override
                                            public void onContentDelta(String delta) {
                                                receivedDeltas.add(delta);
                                                registry.signalCancel(
                                                        "run_stream_cancel",
                                                        ExecutionStopReason.USER_CANCELLED);
                                            }

                                            @Override
                                            public void onCompleted(LlmStreamResult result) {
                                                completedCalled.set(true);
                                            }
                                        },
                                        control));

        assertEquals("llm_cancelled", ex.getErrorCode());
        assertEquals(List.of("块1"), receivedDeltas);
        assertFalse(completedCalled.get());
    }

    @Test
    void chunkLoopReadsExecutionControlWithoutPolling() {
        AtomicInteger cancellationChecks = new AtomicInteger();

        assertEquals("x".repeat(50), streamRepeatedChunks(50, cancellationChecks));
        int firstCheckCount = cancellationChecks.get();
        assertEquals("x".repeat(200), streamRepeatedChunks(200, cancellationChecks));
        int secondCheckCount = cancellationChecks.get() - firstCheckCount;

        assertTrue(firstCheckCount > 0);
        assertTrue(secondCheckCount > 0);
    }

    @Test
    void cancellationDuringRateLimitWaitAbortsFromExecutionControl() throws Exception {
        LlmProperties props =
                TestProperties.llm()
                        .maxConcurrentPerModel(1)
                        .maxConcurrentBackground(1)
                        .rateLimitAcquireTimeoutMillis(5_000L)
                        .build();
        LlmRateLimiter sharedLimiter = new LlmRateLimiter(null, props);
        LlmClient limitedClient =
                LlmGatewayTestFactory.createGateway(okHttpClient, props, sharedLimiter);
        RuntimeModelProfile profile =
                runtimeProfile("llmprof_cancel_wait", "CancelWaitModel", 30, 120, 1, null);
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        RunEntity run = new RunEntity();
        run.setId("run_wait_cancel");
        run.setExecutionEpoch(1L);
        ExecutionControl control = registry.register(run, null);

        try (LlmRateLimiter.Permit ignored =
                sharedLimiter.acquire(
                        new LlmRateLimiter.AcquireRequest(profile.id(), 1, 0, false, null))) {
            Thread trigger =
                    new Thread(
                            () -> {
                                sleepQuietly(100);
                                registry.signalCancel(
                                        "run_wait_cancel", ExecutionStopReason.USER_CANCELLED);
                            });
            trigger.start();
            long startNanos = System.nanoTime();
            LlmClientException ex =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    limitedClient.stream(
                                            profile,
                                            simpleRequest("wait", 512, 10, 30),
                                            null,
                                            control));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            trigger.join(1_000);

            assertEquals("llm_cancelled", ex.getErrorCode());
            assertTrue(
                    elapsedMs < 2_000L,
                    "cancellation should abort the rate-limit wait, elapsedMs=" + elapsedMs);
            assertEquals(0, requestCount.get());
        }
    }

    private String streamRepeatedChunks(int chunkCount, AtomicInteger cancellationChecks) {
        StringBuilder sseBody = new StringBuilder();
        for (int i = 0; i < chunkCount; i++) {
            sseBody.append("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n");
        }
        sseBody.append("data: [DONE]\n\n");
        enqueueText(200, "text/event-stream", sseBody.toString());
        ExecutionControl countingControl = new ExecutionControl() {
            @Override
            public boolean isCancelled() {
                cancellationChecks.incrementAndGet();
                return false;
            }

            @Override
            public ExecutionStopReason stopReason() {
                return ExecutionStopReason.NONE;
            }

            @Override
            public AutoCloseable bind(Runnable abortAction) {
                return ExecutionControl.NOOP_CLOSEABLE;
            }
        };
        LlmStreamResult result =
                client.stream(
                        runtimeProfile(),
                        simpleRequest("chunk-loop", 512, 10, null),
                        null,
                        countingControl);
        return result.content();
    }

    @Test
    void mapsHttpStatus401_429_500Correctly() {
        int[] statuses = {401, 429, 500};
        String[] expectedCodes = {"llm_auth_failed", "llm_rate_limited", "llm_provider_error"};

        for (int i = 0; i < statuses.length; i++) {
            int status = statuses[i];
            String expectedCode = expectedCodes[i];

            enqueueText(status, "application/json", "{\"error\":\"err\"}");
            LlmClientException streamEx =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    client.stream(
                                            runtimeProfile(),
                                            simpleRequest("hi", 128, 10, null),
                                            null));
            assertEquals(expectedCode, streamEx.getErrorCode());
            assertEquals(status, streamEx.getStatusCode());

            enqueueText(status, "application/json", "{\"error\":\"err\"}");
            LlmClientException completeEx =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    client.complete(
                                            runtimeProfile(),
                                            simpleRequest("hi", 128, 10, null)));
            assertEquals(expectedCode, completeEx.getErrorCode());
            assertEquals(status, completeEx.getStatusCode());
        }
    }

    @Test
    void handlesInStreamErrorAndEofWithoutDoneAndToolArgLimit() {
        // 1. 流内 error 事件
        enqueueText(
                200,
                "text/event-stream",
                "data: {\"error\":{\"message\":\"upstream failure\"}}\n\n");
        LlmClientException errEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(),
                                        simpleRequest("err", 128, 10, null),
                                        null));
        assertEquals("llm_provider_error", errEx.getErrorCode());

        // 2. 无 [DONE] 正常关闭连接
        enqueueText(
                200,
                "text/event-stream",
                "data: {\"choices\":[{\"delta\":{\"content\":\"无DONE结束\"},\"finish_reason\":\"stop\"}]}\n\n");
        AtomicBoolean completedWithoutDone = new AtomicBoolean(false);
        LlmStreamResult noDoneResult =
                client.stream(
                        runtimeProfile(),
                        simpleRequest("nodone", 128, 10, null),
                        new LlmStreamListener() {
                            @Override
                            public void onCompleted(LlmStreamResult result) {
                                completedWithoutDone.set(true);
                            }
                        });
        assertEquals("无DONE结束", noDoneResult.content());
        assertEquals(LlmFinishReason.STOP, noDoneResult.finishReason());
        assertTrue(completedWithoutDone.get());

        // 3. Tool arguments 超出 64KB 上限
        String oversizedArgs = "a".repeat(OpenAiChatCompletionsAdapter.MAX_TOOL_ARGUMENT_BYTES + 1);
        String toolLimitSse =
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_big\",\"function\":{\"name\":\"big_tool\",\"arguments\":\""
                        + oversizedArgs
                        + "\"}}]}}]}\n\n";
        enqueueText(200, "text/event-stream", toolLimitSse);
        LlmClientException limitEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(),
                                        simpleRequest("big", 128, 10, null),
                                        null));
        assertEquals("llm_protocol_error", limitEx.getErrorCode());
    }

    @Test
    void doneEventCancelsEventSourceImmediatelyEvenWhenServerDelaysClose() throws Exception {
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"done-fast\"}}]}\n\ndata: [DONE]\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        sleepQuietly(3200);
                        out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });

        long startNanos = System.nanoTime();
        LlmStreamResult result =
                client.stream(runtimeProfile(10, 20), simpleRequest("done", 128, 10, 20), null);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("done-fast", result.content());
        assertTrue(elapsedMs < 1500L, "收到 [DONE] 后应立即返回而非等待服务端关连接, elapsedMs=" + elapsedMs);

        long deadlineWait = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        while (okHttpClient.dispatcher().runningCallsCount() > 0
                && System.nanoTime() < deadlineWait) {
            Thread.sleep(10);
        }
        assertEquals(0, okHttpClient.dispatcher().runningCallsCount());
    }

    @Test
    void doesNotFollow302RedirectAndThrowsLlmProviderError() {
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Location", baseUrl() + "/redirected");
                    exchange.sendResponseHeaders(302, -1);
                });
        enqueueText(
                200,
                "text/event-stream",
                "data: {\"choices\":[{\"delta\":{\"content\":\"leaked\"}}]}\n\ndata: [DONE]\n\n");

        LlmClientException streamEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(),
                                        simpleRequest("redir", 128, 10, null),
                                        null));
        assertEquals("llm_provider_error", streamEx.getErrorCode());
        assertEquals(302, streamEx.getStatusCode());
        assertEquals(1, requestCount.get());

        // 清空剩余处理器后验证非流式 complete() 同样禁止跟随 302
        handlers.clear();
        requestCount.set(0);
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Location", baseUrl() + "/redirected");
                    exchange.sendResponseHeaders(302, -1);
                });
        enqueueText(
                200,
                "application/json",
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"leaked\"}}]}");
        LlmClientException completeEx =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.complete(
                                        runtimeProfile(),
                                        simpleRequest("redir", 128, 10, null)));
        assertEquals("llm_provider_error", completeEx.getErrorCode());
        assertEquals(302, completeEx.getStatusCode());
        assertEquals(1, requestCount.get());
    }

    @Test
    void continuousSlowStreamExceedingTotalTimeoutAbortsPromptlyAtTotalTimeout() {
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        for (int i = 0; i < 10; i++) {
                            out.write(
                                    "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n"
                                            .getBytes(StandardCharsets.UTF_8));
                            out.flush();
                            sleepQuietly(250);
                        }
                        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });

        long startNanos = System.nanoTime();
        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(5, 1),
                                        simpleRequest("slow-total", 512, 5, 1),
                                        null));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("llm_timeout", ex.getErrorCode());
        assertTrue(
                elapsedMs < 2000L,
                "总超时应按 totalTimeoutSec=1s 严格触发而不应被放宽, elapsedMs=" + elapsedMs);
    }

    @Test
    void preHeaderCancellationThrowsLlmCancelledWithoutWaitingForHeaders() {
        handlers.add(
                exchange -> {
                    sleepQuietly(2500);
                    byte[] body =
                            "data: {\"choices\":[{\"delta\":{\"content\":\"late\"}}]}\n\ndata: [DONE]\n\n"
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });

        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        RunEntity run = new RunEntity();
        run.setId("run_slow_header_cancel");
        run.setExecutionEpoch(1L);
        ExecutionControl control = registry.register(run, null);
        Thread canceller =
                new Thread(
                        () -> {
                            sleepQuietly(100);
                            registry.signalCancel(
                                    "run_slow_header_cancel", ExecutionStopReason.USER_CANCELLED);
                        });
        canceller.start();

        long startNanos = System.nanoTime();
        LlmClientException ex =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                client.stream(
                                        runtimeProfile(10, 10),
                                        simpleRequest("slow-header", 512, 10, 10),
                                        null,
                                        control));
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
        enqueueText(200, "text/event-stream", sseBody);

        List<String> reasoningDeltas = new CopyOnWriteArrayList<>();
        LlmStreamResult result =
                client.stream(
                        runtimeProfile(),
                        simpleRequest("hi", 512, 10, null),
                        new LlmStreamListener() {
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
        List<LlmToolDefinition> tools =
                List.of(new LlmToolDefinition("ping", "", Map.of("type", "object")));

        // 1. parallelToolCalls=true 且存在 tools 时下发 parallel_tool_calls: true
        enqueueText(200, "text/event-stream", sseBody);
        client.stream(
                runtimeProfile(),
                LlmRequest.builder()
                        .messages(List.of(LlmMessage.ofText(LlmRole.USER, "hi")))
                        .tools(tools)
                        .toolChoice(LlmToolChoice.AUTO)
                        .maxTokens(128)
                        .temperature(0.0)
                        .timeoutSeconds(10)
                        .totalTimeoutSeconds(30)
                        .parallelToolCalls(Boolean.TRUE)
                        .build(),
                null);
        CapturedRequest enabledReq = capturedRequests.poll(2, TimeUnit.SECONDS);
        assertNotNull(enabledReq);
        JsonNode enabledBody = JSON_MAPPER.readTree(enabledReq.body());
        assertTrue(enabledBody.path("parallel_tool_calls").asBoolean());

        // 2. parallelToolCalls=null/false 时不下发 parallel_tool_calls
        enqueueText(200, "text/event-stream", sseBody);
        client.stream(
                runtimeProfile(),
                LlmRequest.builder()
                        .messages(List.of(LlmMessage.ofText(LlmRole.USER, "hi")))
                        .tools(tools)
                        .toolChoice(LlmToolChoice.AUTO)
                        .maxTokens(128)
                        .temperature(0.0)
                        .timeoutSeconds(10)
                        .totalTimeoutSeconds(30)
                        .parallelToolCalls(Boolean.FALSE)
                        .build(),
                null);
        CapturedRequest disabledReq = capturedRequests.poll(2, TimeUnit.SECONDS);
        assertNotNull(disabledReq);
        JsonNode disabledBody = JSON_MAPPER.readTree(disabledReq.body());
        assertFalse(disabledBody.has("parallel_tool_calls"));
    }

    @Test
    void usesProfileScopedConcurrencyAndRpmLimitInRateLimiter() {
        LlmProperties props =
                TestProperties.llm()
                        .maxConcurrentPerModel(4)
                        .maxConcurrentBackground(4)
                        .rateLimitAcquireTimeoutMillis(80L)
                        .maxRpmPerModel(0)
                        .rateLimitLeaseMillis(30_000L)
                        .rateLimitRenewIntervalMillis(10_000L)
                        .build();
        LlmRateLimiter sharedLimiter = new LlmRateLimiter(null, props);
        LlmClient limitedClient =
                LlmGatewayTestFactory.createGateway(okHttpClient, props, sharedLimiter);

        RuntimeModelProfile strictProfile =
                runtimeProfile("llmprof_strict_rpm", "StrictRpmModel", 30, 120, 2, 1);
        RuntimeModelProfile separateProfile =
                runtimeProfile("llmprof_separate_rpm", "SeparateRpmModel", 30, 120, 2, null);

        String jsonBody =
                """
                {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                """;
        enqueueText(200, "application/json", jsonBody);
        enqueueText(200, "application/json", jsonBody);

        // strictProfile 首次调用成功（消耗其 1 RPM）
        LlmCompleteResult r1 =
                limitedClient.complete(strictProfile, simpleRequest("hi", 64, 10, null));
        assertEquals("ok", r1.content());

        // strictProfile 第二次立即触发 429 llm_rate_limited（按 profile.maxRpm=1 生效）
        LlmClientException limited =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                limitedClient.complete(
                                        strictProfile, simpleRequest("hi2", 64, 10, null)));
        assertEquals("llm_rate_limited", limited.getErrorCode());
        assertEquals(429, limited.getStatusCode());

        // 同 baseUrl + model 但不同 profileId 的模型桶相互隔离，且 maxRpm=null 回退全局默认(0=不限)
        LlmCompleteResult r2 =
                limitedClient.complete(separateProfile, simpleRequest("hi3", 64, 10, null));
        assertEquals("ok", r2.content());
    }

    @Test
    void streamPathEnforcesProfileScopedMaxConcurrencyAndMaxRpm() throws Exception {
        LlmProperties props =
                TestProperties.llm()
                        .maxConcurrentPerModel(4)
                        .maxConcurrentBackground(4)
                        .rateLimitAcquireTimeoutMillis(80L)
                        .maxRpmPerModel(0)
                        .rateLimitLeaseMillis(30_000L)
                        .rateLimitRenewIntervalMillis(10_000L)
                        .build();
        LlmRateLimiter sharedLimiter = new LlmRateLimiter(null, props);
        LlmClient limitedClient =
                LlmGatewayTestFactory.createGateway(okHttpClient, props, sharedLimiter);

        RuntimeModelProfile profileA =
                runtimeProfile("llmprof_stream_a", "StreamProfileA", 30, 120, 1, 2);
        RuntimeModelProfile profileB =
                runtimeProfile("llmprof_stream_b", "StreamProfileB", 30, 120, 1, 1);

        String fastSse =
                "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
        CountDownLatch streamAInFlight = new CountDownLatch(1);
        CountDownLatch releaseStreamA = new CountDownLatch(1);

        // 1. profileA 首个流式请求占用其唯一的并发槽位 (profile.maxConcurrency=1 < global 4)
        handlers.add(
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(
                                "data: {\"choices\":[{\"delta\":{\"content\":\"a1\"}}]}\n\n"
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        streamAInFlight.countDown();
                        try {
                            releaseStreamA.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });
        // profileB 并发流式请求响应
        enqueueText(200, "text/event-stream", fastSse);

        AtomicReference<LlmStreamResult> firstStreamResult = new AtomicReference<>();
        AtomicReference<Throwable> firstStreamError = new AtomicReference<>();
        Thread streamAThread = new Thread(() -> {
            try {
                firstStreamResult.set(
                        limitedClient.stream(
                                profileA, simpleRequest("a1", 64, 10, 30), null));
            } catch (Throwable t) {
                firstStreamError.set(t);
            }
        });
        streamAThread.start();
        try {
            assertTrue(streamAInFlight.await(2, TimeUnit.SECONDS));

            // profileA 在途=1，触发 profileA.maxConcurrency=1 限流
            LlmClientException concLimited = assertThrows(
                    LlmClientException.class,
                    () -> limitedClient.stream(
                            profileA, simpleRequest("a2-concurrent", 64, 10, 30), null));
            assertEquals("llm_rate_limited", concLimited.getErrorCode());
            assertEquals(429, concLimited.getStatusCode());

            // 同 baseUrl + model 但不同 profileId 的 profileB 不受 profileA 并发上限影响，可并发完成
            LlmStreamResult bResult = limitedClient.stream(
                    profileB, simpleRequest("b1", 64, 10, 30), null);
            assertEquals("ok", bResult.content());
        } finally {
            releaseStreamA.countDown();
            streamAThread.join(3_000);
        }
        assertEquals(null, firstStreamError.get());
        assertNotNull(firstStreamResult.get());
        assertEquals("a1", firstStreamResult.get().content());

        // 2. 验证 stream() 路径 maxRpm 透传与隔离：
        // profileB (maxRpm=1) 已消耗 1 次，再次 stream 被 429 拒绝
        LlmClientException bRpmLimited = assertThrows(
                LlmClientException.class,
                () -> limitedClient.stream(
                        profileB, simpleRequest("b2", 64, 10, 30), null));
        assertEquals("llm_rate_limited", bRpmLimited.getErrorCode());
        assertEquals(429, bRpmLimited.getStatusCode());

        // profileA (maxRpm=2) 释放并发后可完成第 2 次 stream，第 3 次被 429 拒绝
        enqueueText(200, "text/event-stream", fastSse);
        LlmStreamResult a2Result = limitedClient.stream(
                profileA, simpleRequest("a2", 64, 10, 30), null);
        assertEquals("ok", a2Result.content());

        LlmClientException aRpmLimited = assertThrows(
                LlmClientException.class,
                () -> limitedClient.stream(
                        profileA, simpleRequest("a3", 64, 10, 30), null));
        assertEquals("llm_rate_limited", aRpmLimited.getErrorCode());
        assertEquals(429, aRpmLimited.getStatusCode());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
