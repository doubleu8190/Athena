package com.athena.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.execution.ExecutionControl;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MCP 工具调用高并发压力测试（Streamable HTTP Classic/Modern、Stdio 串行化、健康检查与失效重建）。
 */
class McpTransportClientConcurrencyStressTest {

    private static final int TEST_MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static SSLContext serverSslContext;
    private static SSLSocketFactory sslSocketFactory;
    private static X509TrustManager trustManager;

    private HttpsServer httpsServer;
    private final AtomicReference<HttpHandler> activeHandler = new AtomicReference<>();
    private final List<McpTransportClient> createdClients = new ArrayList<>();
    private OkHttpClient okHttpClient;
    private String rpcUrl;

    @BeforeAll
    static void initTestTls() throws Exception {
        Path tempDir = Files.createTempDirectory("athena-mcp-stress-tls-");
        Path ksPath = tempDir.resolve("server.p12");
        try {
            String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            Process proc = new ProcessBuilder(
                    keytool,
                    "-genkeypair",
                    "-alias",
                    "localhost",
                    "-keyalg",
                    "RSA",
                    "-keysize",
                    "2048",
                    "-validity",
                    "1",
                    "-dname",
                    "CN=localhost",
                    "-ext",
                    "SAN=DNS:localhost,IP:127.0.0.1",
                    "-keystore",
                    ksPath.toString(),
                    "-storetype",
                    "PKCS12",
                    "-storepass",
                    "changeit",
                    "-keypass",
                    "changeit")
                    .redirectErrorStream(true)
                    .start();
            if (proc.waitFor() != 0) {
                throw new IllegalStateException("keytool failed");
            }

            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(ksPath)) {
                ks.load(in, "changeit".toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "changeit".toCharArray());
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    trustManager = x509;
                    break;
                }
            }
            serverSslContext = SSLContext.getInstance("TLS");
            serverSslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            sslSocketFactory = serverSslContext.getSocketFactory();
        } finally {
            Files.deleteIfExists(ksPath);
            Files.deleteIfExists(tempDir);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        httpsServer = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(serverSslContext));
        httpsServer.setExecutor(Executors.newCachedThreadPool());
        httpsServer.createContext(
                "/rpc",
                exchange -> {
                    HttpHandler handler = activeHandler.get();
                    try {
                        if (handler != null) {
                            handler.handle(exchange);
                        } else {
                            sendResponse(exchange, 404, "text/plain", "");
                        }
                    } catch (Throwable t) {
                        System.err.println("[STRESS-SERVER-ERR] " + t);
                        throw t;
                    }
                });
        httpsServer.start();
        rpcUrl = "https://localhost:" + httpsServer.getAddress().getPort() + "/rpc";
        okHttpClient = new OkHttpClient.Builder().sslSocketFactory(sslSocketFactory, trustManager).build();
    }

    @AfterEach
    void tearDown() {
        createdClients.forEach(McpTransportClient::close);
        createdClients.clear();
        if (okHttpClient != null) {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        }
        if (httpsServer != null) {
            httpsServer.stop(0);
        }
    }

    private McpTransportClient newPoolClient(AtomicLong ticker, McpSessionPoolProperties props) {
        McpTransportClient client = new McpTransportClient(
                Set.of("PATH"),
                Map.of("PATH", "/usr/bin:/bin"),
                okHttpClient,
                Duration.ofSeconds(15),
                TEST_MAX_RESPONSE_BYTES,
                props,
                ticker::get,
                null,
                null);
        createdClients.add(client);
        return client;
    }

    @Test
    void highConcurrencyClassicHttpPoolSharesSessionAndIsolatesArguments() throws Exception {
        AtomicInteger initCount = new AtomicInteger();
        AtomicInteger callCount = new AtomicInteger();
        activeHandler.set(
                exchange -> {
                    if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                            || "DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
                        return;
                    }
                    if ("initialize".equals(method)) {
                        int n = initCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "stress-classic-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                                        + "\"capabilities\":{\"tools\":{}},"
                                        + "\"serverInfo\":{\"name\":\"stress\",\"version\":\"1.0\"}}}");
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        callCount.incrementAndGet();
                        String tag = MAPPER.readTree(body).path("params").path("arguments").path("tag").asText();
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"echo:" + tag
                                        + "\"}]}}");
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client = newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);

        int threads = 32;
        int rounds = 20;
        long[] latenciesNs = runStressWorkload(
                "Classic-HTTP",
                threads,
                rounds,
                reqId -> {
                    String tag = "c-" + reqId;
                    String text = client.callTool(
                                    "srv-stress-classic",
                                    config,
                                    Map.of(),
                                    "echo",
                                    Map.of("tag", tag),
                                    Duration.ofSeconds(10),
                                    false,
                                    null,
                                    null,
                                    ExecutionControl.NONE)
                            .get("content")
                            .get(0)
                            .get("text")
                            .asText();
                    assertEquals("echo:" + tag, text);
                });

        assertEquals(1, initCount.get(), "Classic HTTP 并发压测只应初始化 1 个会话");
        assertEquals(threads * rounds, callCount.get());
        assertEquals(1, client.sessionCount());
        assertEquals(0, client.closedSessionCount());
        assertTrue(latenciesNs.length == threads * rounds);
    }

    @Test
    void highConcurrencyModernHttpSharesStatelessClientAndIsolatesArguments() throws Exception {
        AtomicInteger discoverCount = new AtomicInteger();
        AtomicInteger initCount = new AtomicInteger();
        AtomicInteger callCount = new AtomicInteger();
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        discoverCount.incrementAndGet();
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"supportedVersions\":[\"2026-07-28\"],"
                                        + "\"capabilities\":{\"tools\":{}},"
                                        + "\"ttlMs\":0,\"cacheScope\":\"private\","
                                        + "\"_meta\":{\"io.modelcontextprotocol/serverInfo\":"
                                        + "{\"name\":\"stress-modern\",\"version\":\"1.0\"}}}}");
                        return;
                    }
                    if ("initialize".equals(method)) {
                        initCount.incrementAndGet();
                        sendResponse(exchange, 500, "text/plain", "should_not_initialize");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        callCount.incrementAndGet();
                        String tag = MAPPER.readTree(body).path("params").path("arguments").path("tag").asText();
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"content\":[{\"type\":\"text\",\"text\":\"modern:" + tag + "\"}],"
                                        + "\"structuredContent\":{\"tag\":\"" + tag + "\"}}}");
                        return;
                    }
                    if ("tools/list".equals(method)) {
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"ttlMs\":60000,\"cacheScope\":\"private\","
                                        + "\"tools\":[{\"name\":\"echo\",\"description\":\"echo\","
                                        + "\"inputSchema\":{\"type\":\"object\"},"
                                        + "\"outputSchema\":{\"type\":\"object\"}}]}}");
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client = newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);

        int threads = 32;
        int rounds = 20;
        runStressWorkload(
                "Modern-HTTP",
                threads,
                rounds,
                reqId -> {
                    String tag = "m-" + reqId;
                    String text = client.callTool(
                                    "srv-stress-modern",
                                    config,
                                    Map.of(),
                                    "echo",
                                    Map.of("tag", tag),
                                    Duration.ofSeconds(10),
                                    false,
                                    null,
                                    null,
                                    ExecutionControl.NONE)
                            .get("content")
                            .get(0)
                            .get("text")
                            .asText();
                    assertEquals("modern:" + tag, text);
                });

        assertEquals(1, discoverCount.get(), "Modern HTTP 并发压测只应探测 1 次");
        assertEquals(0, initCount.get());
        assertEquals(threads * rounds, callCount.get());
        assertEquals(1, client.sessionCount());
    }

    @Test
    void highConcurrencyStdioPoolSerializesOutboundWithoutCorruption() throws Exception {
        Path statusFile = Files.createTempFile("athena-mcp-stress-stdio-", ".log");
        String script =
                "echo started >> \"$1\"; "
                        + "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "idx=$(printf '%s' \"$line\" | sed -E -n 's/.*\"idx\":([0-9]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"stress-stdio\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:%s\"}]}}\\n' \"$id\" \"$idx\" ;; "
                        + "*\\\"ping\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client = newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        try {
            StdioConfig config = new StdioConfig(
                    "/bin/sh",
                    List.of("-c", script, "stress-stdio", statusFile.toString()),
                    "/tmp");
            int threads = 16;
            int rounds = 10;
            runStressWorkload(
                    "Classic-Stdio",
                    threads,
                    rounds,
                    reqId -> {
                        String text = client.callTool(
                                        "srv-stress-stdio",
                                        config,
                                        Map.of(),
                                        "echo",
                                        Map.of("idx", reqId),
                                        Duration.ofSeconds(15),
                                        false,
                                        null,
                                        null,
                                        ExecutionControl.NONE)
                                .get("content")
                                .get(0)
                                .get("text")
                                .asText();
                        assertEquals("ok:" + reqId, text);
                    });

            assertEquals(1, client.sessionCount());
            assertEquals(0, client.closedSessionCount());
            long started = Files.readAllLines(statusFile).stream().filter("started"::equals).count();
            assertEquals(2L, started, "首次连接应仅启动 Modern 探测与 Classic 回退两个子进程");
        } finally {
            client.close();
            Files.deleteIfExists(statusFile);
        }
    }

    @Test
    void concurrentHealthCheckSessionInvalidationAndEvictionStayBounded() throws Exception {
        AtomicInteger initCount = new AtomicInteger();
        AtomicInteger callCount = new AtomicInteger();
        AtomicBoolean expireOnce = new AtomicBoolean(true);
        AtomicReference<String> expiredSession = new AtomicReference<>("");
        activeHandler.set(
                exchange -> {
                    if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                            || "DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
                        return;
                    }
                    if ("initialize".equals(method)) {
                        int n = initCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "evict-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                                        + "\"capabilities\":{\"tools\":{}},"
                                        + "\"serverInfo\":{\"name\":\"evict\",\"version\":\"1.0\"}}}");
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("ping".equals(method)) {
                        sendResponse(exchange, 200, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{}}");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        int count = callCount.incrementAndGet();
                        String sess = String.valueOf(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                        if (count == 25 && expireOnce.compareAndSet(true, false)) {
                            expiredSession.set(sess);
                        }
                        if (sess.equals(expiredSession.get())) {
                            sendResponse(exchange, 404, "text/plain", "");
                            return;
                        }
                        String tag = MAPPER.readTree(body).path("params").path("arguments").path("tag").asText();
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                                        + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:" + tag + "\"}]}}");
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client = newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 8, 2));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);

        int threads = 24;
        int rounds = 10;
        runStressWorkload(
                "HTTP-Retry-Rebuild",
                threads,
                rounds,
                reqId -> {
                    String tag = "r-" + reqId;
                    String text = client.callTool(
                                    "srv-stress-rebuild",
                                    config,
                                    Map.of(),
                                    "echo",
                                    Map.of("tag", tag),
                                    Duration.ofSeconds(10),
                                    true,
                                    null,
                                    null,
                                    ExecutionControl.NONE)
                            .get("content")
                            .get(0)
                            .get("text")
                            .asText();
                    assertEquals("ok:" + tag, text);
                });

        assertTrue(initCount.get() >= 2, "会话被服务端拒绝后应发生重建");
        assertTrue(client.sessionCount() <= 8, "会话数不应超过 maxSessions=8");
        client.close();
        assertEquals(0, client.sessionCount());
    }

    @FunctionalInterface
    private interface StressOperation {
        void execute(int requestId) throws Exception;
    }

    private static long[] runStressWorkload(
            String label, int threads, int roundsPerThread, StressOperation op) throws Exception {
        int totalRequests = threads * roundsPerThread;
        long[] latenciesNs = new long[totalRequests];
        AtomicInteger nextId = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>(threads);
        long wallStartNs = System.nanoTime();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(
                        executor.submit(
                                () -> {
                                    ready.countDown();
                                    start.await(10, TimeUnit.SECONDS);
                                    for (int r = 0; r < roundsPerThread; r++) {
                                        int id = nextId.getAndIncrement();
                                        long s = System.nanoTime();
                                        op.execute(id);
                                        latenciesNs[id] = System.nanoTime() - s;
                                    }
                                    return null;
                                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        long wallMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStartNs));
        long[] sorted = Arrays.copyOf(latenciesNs, latenciesNs.length);
        Arrays.sort(sorted);
        double qps = (totalRequests * 1000.0) / wallMs;
        double p50Ms = sorted[(int) (sorted.length * 0.50)] / 1_000_000.0;
        double p95Ms = sorted[(int) (sorted.length * 0.95)] / 1_000_000.0;
        double p99Ms = sorted[Math.min(sorted.length - 1, (int) (sorted.length * 0.99))] / 1_000_000.0;
        double maxMs = sorted[sorted.length - 1] / 1_000_000.0;
        System.out.printf(
                "[STRESS] %s | threads=%d total=%d wall=%dms qps=%.1f p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms%n",
                label, threads, totalRequests, wallMs, qps, p50Ms, p95Ms, p99Ms, maxMs);
        return latenciesNs;
    }

    private static String readRequestBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void sendResponse(
            HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } else {
            exchange.close();
        }
    }

    private static String extractJsonRpcId(String body) {
        try {
            JsonNode node = MAPPER.readTree(body);
            JsonNode idNode = node.get("id");
            return idNode != null ? MAPPER.writeValueAsString(idNode) : "null";
        } catch (Exception e) {
            return "1";
        }
    }

    private static String extractJsonRpcMethod(String body) {
        try {
            JsonNode node = MAPPER.readTree(body);
            JsonNode m = node.get("method");
            return m != null ? m.asText("") : "";
        } catch (Exception e) {
            return "";
        }
    }
}
