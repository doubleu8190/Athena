package com.athena.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.TestProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunExecutionControlRegistry;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolRetryExecutor;
import com.athena.web.DomainException;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class ExecutionControlInterruptTest {

    private static RunEntity runOf(String id) {
        RunEntity run = new RunEntity();
        run.setId(id);
        run.setExecutionEpoch(1L);
        return run;
    }

    @Test
    void toolRetryExecutorStopsImmediatelyOnCancellationWithoutRetrying() {
        ToolProperties props = ToolProperties.defaults();
        ToolRetryExecutor executor = new ToolRetryExecutor(props);
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        var control = registry.register(runOf("run_retry"), null);
        AtomicInteger calls = new AtomicInteger();

        ToolExecutionResult result = executor.execute(
                true,
                true,
                "mcp_tool_transient_failed",
                "transient",
                "mcp_call_failed",
                "failed",
                control,
                remaining -> {
                    calls.incrementAndGet();
                    registry.signalCancel("run_retry", ExecutionStopReason.USER_CANCELLED);
                    return ToolExecutionResult.error("mcp_tool_transient_failed", "boom");
                });

        assertEquals(1, calls.get());
        assertEquals("tool_cancelled", result.errorCode());
    }

    @Test
    void localProcessSandboxAbortsLongRunningProcessOnCancel() {
        SandboxProperties sandboxProps = SandboxProperties.defaults();
        SkillProperties skillProps = SkillProperties.defaults();
        LocalProcessSandboxClient client = new LocalProcessSandboxClient(sandboxProps, skillProps);
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        var control = registry.register(runOf("run_local_sbx"), null);

        ScheduledExecutorService trigger = Executors.newSingleThreadScheduledExecutor();
        try {
            trigger.schedule(
                    () -> registry.signalCancel("run_local_sbx", ExecutionStopReason.USER_CANCELLED),
                    300,
                    TimeUnit.MILLISECONDS);
            long startNs = System.nanoTime();
            DomainException ex = assertThrows(
                    DomainException.class,
                    () -> client.execute(
                            new SandboxExecutionRequest(
                                    "sbx_cancel_local",
                                    "python",
                                    null,
                                    null,
                                    "import time\ntime.sleep(30)\n",
                                    "{}",
                                    Duration.ofSeconds(30),
                                    List.of()),
                            control));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertEquals("sandbox_cancelled", ex.getCode());
            assertTrue(elapsedMs < 5000, "expected quick abort, got " + elapsedMs + "ms");
        } finally {
            trigger.shutdownNow();
        }
    }

    @Test
    void remoteHttpSandboxCancelsInFlightCallOnCancel() throws Exception {
        java.util.concurrent.CountDownLatch cancelReceived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> cancelPath =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> cancelToken =
                new java.util.concurrent.atomic.AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/execute", exchange -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"exit_code\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/v1/executions/", exchange -> {
            cancelPath.set(exchange.getRequestURI().getPath());
            cancelToken.set(exchange.getRequestHeaders().getFirst("X-Sandbox-Token"));
            byte[] body = "{\"execution_id\":\"sbx_cancel_remote\",\"cancelled\":true}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            cancelReceived.countDown();
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        try {
            int port = server.getAddress().getPort();
            SandboxProperties sandboxProps = TestProperties.sandbox(SandboxProperties.defaults())
                    .endpoint("http://127.0.0.1:" + port)
                    .authToken("test-token")
                    .build();
            RemoteHttpSandboxClient client = new RemoteHttpSandboxClient(sandboxProps, new OkHttpClient());
            RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
            var control = registry.register(runOf("run_remote_sbx"), null);

            ScheduledExecutorService trigger = Executors.newSingleThreadScheduledExecutor();
            try {
                trigger.schedule(
                        () -> registry.signalCancel("run_remote_sbx", ExecutionStopReason.USER_CANCELLED),
                        200,
                        TimeUnit.MILLISECONDS);
                long startNs = System.nanoTime();
                DomainException ex = assertThrows(
                        DomainException.class,
                        () -> client.execute(
                                new SandboxExecutionRequest(
                                        "sbx_cancel_remote",
                                        "python",
                                        null,
                                        null,
                                        "print(1)",
                                        "{}",
                                        Duration.ofSeconds(20),
                                        List.of()),
                                control));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                assertEquals("sandbox_cancelled", ex.getCode());
                assertTrue(elapsedMs < 5000, "expected quick abort, got " + elapsedMs + "ms");
                assertTrue(cancelReceived.await(3, TimeUnit.SECONDS), "expected remote cancel call");
                assertEquals("/v1/executions/sbx_cancel_remote/cancel", cancelPath.get());
                assertEquals("test-token", cancelToken.get());
            } finally {
                trigger.shutdownNow();
            }
        } finally {
            server.stop(0);
        }
    }
}
