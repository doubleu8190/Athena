package com.athena.knowledge.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 JDK 内置 HttpServer 的轻量级真实本地 HTTP 测试服务（零 MockWebServer）。
 */
final class LocalHttpTestServer implements AutoCloseable {

    record StubResponse(int statusCode, Map<String, String> headers, String body, long delayMs) {
        static StubResponse okJson(String body) {
            return new StubResponse(200, Map.of("Content-Type", "application/json"), body, 0);
        }

        static StubResponse status(int code, String body) {
            return new StubResponse(code, Map.of("Content-Type", "application/json"), body, 0);
        }

        static StubResponse redirect(int code, String location) {
            return new StubResponse(code, Map.of("Location", location), "", 0);
        }

        static StubResponse delayedOkJson(String body, long delayMs) {
            return new StubResponse(200, Map.of("Content-Type", "application/json"), body, delayMs);
        }
    }

    record CapturedRequest(String method, String path, Map<String, String> headers, String body) {
        String header(String name) {
            for (var entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue();
                }
            }
            return null;
        }
    }

    private final HttpServer server;
    private final Queue<StubResponse> responses = new ConcurrentLinkedQueue<>();
    private final BlockingQueue<CapturedRequest> requests = new LinkedBlockingQueue<>();
    private final AtomicInteger requestCount = new AtomicInteger(0);

    LocalHttpTestServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    void enqueue(StubResponse response) {
        responses.add(response);
    }

    String url(String path) {
        String normalized = path.startsWith("/") ? path : "/" + path;
        return "http://localhost:" + server.getAddress().getPort() + normalized;
    }

    int getRequestCount() {
        return requestCount.get();
    }

    CapturedRequest takeRequest() throws InterruptedException {
        CapturedRequest req = requests.poll(5, TimeUnit.SECONDS);
        if (req == null) {
            throw new AssertionError("Expected HTTP request but timed out");
        }
        return req;
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> {
            if (!v.isEmpty()) {
                headers.put(k, v.get(0));
            }
        });
        String rawPath = exchange.getRequestURI().getRawPath();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        String fullPath = rawQuery != null ? rawPath + "?" + rawQuery : rawPath;
        requests.add(new CapturedRequest(exchange.getRequestMethod(), fullPath, headers, body));

        StubResponse next = responses.poll();
        if (next == null) {
            byte[] err = "{\"error\":\"no_enqueued_response\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, err.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(err);
            }
            return;
        }
        if (next.delayMs() > 0) {
            try {
                Thread.sleep(next.delayMs());
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        next.headers().forEach((k, v) -> exchange.getResponseHeaders().set(k, v));
        byte[] bytes = next.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(next.statusCode(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } else {
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
