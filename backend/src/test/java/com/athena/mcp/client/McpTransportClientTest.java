package com.athena.mcp.client;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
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
import org.springframework.http.HttpStatus;

class McpTransportClientTest {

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
        Path tempDir = Files.createTempDirectory("athena-mcp-tls-");
        Path ksPath = tempDir.resolve("server.p12");
        try {
            String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            Process proc =
                    new ProcessBuilder(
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
            int exit = proc.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("keytool failed with exit=" + exit);
            }

            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(ksPath)) {
                ks.load(in, "changeit".toCharArray());
            }

            KeyManagerFactory kmf =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "changeit".toCharArray());

            TrustManagerFactory tmf =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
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
                    if (handler != null) {
                        handler.handle(exchange);
                    } else {
                        sendResponse(exchange, 404, "text/plain", "");
                    }
                });
        httpsServer.start();
        rpcUrl = "https://localhost:" + httpsServer.getAddress().getPort() + "/rpc";
        okHttpClient =
                new OkHttpClient.Builder().sslSocketFactory(sslSocketFactory, trustManager).build();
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

    private <T extends McpTransportClient> T track(T client) {
        createdClients.add(client);
        return client;
    }

    private McpTransportClient newClient(Duration deadline, int maxResponseBytes) {
        return track(
                new McpTransportClient(
                        Set.of("PATH"),
                        Map.of("PATH", "/usr/bin", "ATHENA_MCP_SECRET_KEY", "leak"),
                        okHttpClient,
                        deadline,
                        maxResponseBytes));
    }

    @Test
    void exposesConfiguredDeadlineMaxResponseBytesAndAllowedEnvNames() {
        McpProperties props =
                TestProperties.mcp()
                        .deadlineSeconds(45)
                        .maxResponseBytes(1024 * 1024)
                        .stdioBaseEnvNames("PATH, LANG")
                        .build();

        McpTransportClient client = track(new McpTransportClient(props, okHttpClient));
        assertEquals(Duration.ofSeconds(45), client.getDeadline());
        assertEquals(1024 * 1024, client.getMaxResponseBytes());
        assertEquals(Set.of("PATH", "LANG"), client.getAllowedStdioBaseEnvNames());
    }

    @Test
    void httpDiscoverParsesJsonAndSseResponsesAndEnforcesRedirectAndAuthGuards() {
        AtomicInteger callCount = new AtomicInteger(0);
        AtomicInteger postCount = new AtomicInteger(0);
        List<Map<String, String>> capturedHeaders = Collections.synchronizedList(new ArrayList<>());

        activeHandler.set(
                exchange -> {
                    String httpMethod = exchange.getRequestMethod();
                    if ("GET".equalsIgnoreCase(httpMethod) || "DELETE".equalsIgnoreCase(httpMethod)) {
                        sendResponse(exchange, 405, "text/plain", "");
                        return;
                    }
                    if ("POST".equalsIgnoreCase(httpMethod)) {
                        postCount.incrementAndGet();
                    }
                    String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
                    String sessionHeader = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    capturedHeaders.add(
                            Map.of(
                                    "method",
                                    method,
                                    "auth",
                                    authHeader != null ? authHeader : "",
                                    "session",
                                    sessionHeader != null ? sessionHeader : ""));
                    int n = callCount.get();
                    if ("server/discover".equals(method)) {
                        String errJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                        if (n == 3) {
                            callCount.incrementAndGet();
                            exchange.getResponseHeaders()
                                    .add("Location", "https://169.254.169.254/latest");
                            sendResponse(exchange, 302, "text/plain", "");
                            return;
                        }
                        if (n == 4) {
                            callCount.incrementAndGet();
                            sendResponse(exchange, 403, "text/plain", "");
                            return;
                        }
                        sendResponse(exchange, 200, "application/json", errJson);
                        return;
                    }
                    n = callCount.getAndIncrement();
                    if ("initialize".equals(method)) {
                        if (n == 0) {
                            exchange.getResponseHeaders().add("Mcp-Session-Id", "mcp-sess-1");
                            String sseBody =
                                    "event: message\n"
                                            + "data: {\"jsonrpc\":\"2.0\",\"id\":"
                                            + idJson
                                            + ",\"result\":{\"protocolVersion\":\"2025-03-26\","
                                            + "\"capabilities\":{\"tools\":{}},"
                                            + "\"serverInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}}\n\n";
                            sendResponse(exchange, 200, "text/event-stream", sseBody);
                            return;
                        }
                        if (n == 3) {
                            exchange.getResponseHeaders()
                                    .add("Location", "https://169.254.169.254/latest");
                            sendResponse(exchange, 302, "text/plain", "");
                            return;
                        }
                        sendResponse(exchange, 403, "text/plain", "");
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    String toolsJson =
                            """
                            {
                              "jsonrpc": "2.0",
                              "id": %s,
                              "result": {
                                "tools": [
                                  {
                                    "name": "query_crm",
                                    "description": "查询客户\\u0007信息",
                                    "inputSchema": {"type": "object", "properties": {"id": {"type": "string"}}},
                                    "outputSchema": {"type": "object", "properties": {"name": {"type": "string"}}}
                                  }
                                ]
                              }
                            }
                            """
                                    .formatted(idJson);
                    sendResponse(exchange, 200, "application/json", toolsJson);
                });

        McpTransportClient client = newClient(Duration.ofSeconds(10), TEST_MAX_RESPONSE_BYTES);
        List<DiscoveredMcpTool> tools =
                client.discover(
                        new StreamableHttpConfig(rpcUrl), Map.of("Authorization", "Bearer sec"));
        assertEquals(1, tools.size());
        assertEquals("query_crm", tools.get(0).remoteName());
        assertEquals("查询客户信息", tools.get(0).description());

        assertTrue(capturedHeaders.size() >= 4);
        assertEquals("Bearer sec", capturedHeaders.get(0).get("auth"));
        assertEquals("server/discover", capturedHeaders.get(0).get("method"));
        assertEquals("initialize", capturedHeaders.get(1).get("method"));
        assertEquals("mcp-sess-1", capturedHeaders.get(2).get("session"));
        assertEquals("mcp-sess-1", capturedHeaders.get(3).get("session"));

        DomainException redirectEx =
                assertThrows(
                        DomainException.class,
                        () -> client.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_redirect_rejected", redirectEx.getCode());
        assertEquals(5, postCount.get());

        DomainException deniedEx =
                assertThrows(
                        DomainException.class,
                        () -> client.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_access_denied", deniedEx.getCode());
    }

    @Test
    void sseLongLivedStreamReturnsImmediatelyOnFirstJsonRpcWithoutWaitingForEof() {
        AtomicInteger phase = new AtomicInteger(0);
        activeHandler.set(
                exchange -> {
                    if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                            || "DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                        sendResponse(exchange, 405, "text/plain", "");
                        return;
                    }
                    String reqBody = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(reqBody);
                    String idJson = extractJsonRpcId(reqBody);
                    if ("server/discover".equals(method)) {
                        String errJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                        sendResponse(exchange, 200, "application/json", errJson);
                        return;
                    }
                    int step = phase.getAndIncrement();
                    if (step == 0) {
                        String rawEvent =
                                "event: message\n"
                                        + "data: {\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"protocolVersion\":\"2025-03-26\","
                                        + "\"capabilities\":{\"tools\":{}},"
                                        + "\"serverInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}}\n\n";
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, 0);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(rawEvent.getBytes(StandardCharsets.UTF_8));
                            out.flush();
                            try {
                                Thread.sleep(3200);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        } catch (IOException ignored) {
                            // 客户端收到首个 JSON-RPC 后立即关闭流属预期行为
                        }
                        return;
                    }
                    if (step == 1) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    String toolsJson =
                            """
                            {
                              "jsonrpc": "2.0",
                              "id": %s,
                              "result": {
                                "tools": [
                                  {
                                    "name": "ping",
                                    "description": "健康检查",
                                    "inputSchema": {"type": "object"},
                                    "outputSchema": {"type": "object"}
                                  }
                                ]
                              }
                            }
                            """
                                    .formatted(idJson);
                    sendResponse(exchange, 200, "application/json", toolsJson);
                });

        McpTransportClient client = newClient(Duration.ofSeconds(2), TEST_MAX_RESPONSE_BYTES);
        long startNanos = System.nanoTime();
        List<DiscoveredMcpTool> tools =
                client.discover(new StreamableHttpConfig(rpcUrl), Map.of());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(1, tools.size());
        assertEquals("ping", tools.get(0).remoteName());
        assertTrue(elapsedMs < 2000L, "SSE 应在收到首个 JSON-RPC 后立即返回, elapsedMs=" + elapsedMs);
    }

    @Test
    void discoverSharesSingleDeadlineAcrossInitializeAndPaginatedListTools() {
        AtomicInteger listPagesServed = new AtomicInteger(0);
        activeHandler.set(
                exchange -> {
                    if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                            || "DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                        sendResponse(exchange, 405, "text/plain", "");
                        return;
                    }
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        String errJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                        sendResponse(exchange, 200, "application/json", errJson);
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("initialize".equals(method)) {
                        sleepQuietly(700L);
                        String initJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"protocolVersion\":\"2025-03-26\","
                                        + "\"capabilities\":{\"tools\":{}},"
                                        + "\"serverInfo\":{\"name\":\"slow\",\"version\":\"1.0\"}}}";
                        sendResponse(exchange, 200, "application/json", initJson);
                        return;
                    }
                    int page = listPagesServed.incrementAndGet();
                    if (page == 1) {
                        sleepQuietly(700L);
                        String page1Json =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"tools\":[{\"name\":\"tool_p1\","
                                        + "\"description\":\"p1\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}],"
                                        + "\"nextCursor\":\"cursor_p2\"}}";
                        sendResponse(exchange, 200, "application/json", page1Json);
                        return;
                    }
                    sleepQuietly(900L);
                    String page2Json =
                            "{\"jsonrpc\":\"2.0\",\"id\":"
                                    + idJson
                                    + ",\"result\":{\"tools\":[{\"name\":\"tool_p2\","
                                    + "\"description\":\"p2\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}";
                    sendResponse(exchange, 200, "application/json", page2Json);
                });

        McpTransportClient client = newClient(Duration.ofSeconds(2), TEST_MAX_RESPONSE_BYTES);
        long startNanos = System.nanoTime();
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> client.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(HttpStatus.GATEWAY_TIMEOUT, ex.getStatus());
        assertEquals("mcp_discovery_timeout", ex.getCode());
        assertEquals(2, listPagesServed.get(), "第 1 页应完成，第 2 页在共享截止时间耗尽时超时");
        assertTrue(elapsedMs >= 1800L && elapsedMs < 2900L, "应在单一 2s 截止时间附近超时, elapsedMs=" + elapsedMs);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void rejectsOversizedJsonAndSseResponsesExceedingMaxResponseBytes() {
        McpTransportClient tightClient = newClient(Duration.ofSeconds(5), 128);

        String bigJson =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"pad\":\"" + "x".repeat(200) + "\"}}";
        activeHandler.set(
                exchange -> {
                    readRequestBody(exchange);
                    sendResponse(exchange, 200, "application/json", bigJson);
                });
        DomainException jsonEx =
                assertThrows(
                        DomainException.class,
                        () -> tightClient.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_discovery_result_invalid", jsonEx.getCode());

        String bigSse =
                "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"pad\":\""
                        + "y".repeat(200)
                        + "\"}}\n\n";
        activeHandler.set(
                exchange -> {
                    readRequestBody(exchange);
                    sendResponse(exchange, 200, "text/event-stream", bigSse);
                });
        DomainException sseEx =
                assertThrows(
                        DomainException.class,
                        () -> tightClient.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_discovery_result_invalid", sseEx.getCode());
    }

    @Test
    void stdioEnvironmentWhitelistBlocksAthenaSecretsAndPreservesServerCredentials() {
        McpTransportClient client =
                track(
                        new McpTransportClient(
                                Set.of("PATH", "LANG", "ATHENA_MCP_SECRET_KEY"),
                                Map.of(
                                        "PATH",
                                        "/usr/bin:/bin",
                                        "LANG",
                                        "en_US.UTF-8",
                                        "HOME",
                                        "/Users/secret",
                                        "ATHENA_MCP_SECRET_KEY",
                                        "super-master-key",
                                        "AWS_SECRET_ACCESS_KEY",
                                        "aws-leak"),
                                okHttpClient,
                                Duration.ofSeconds(5),
                                1024 * 1024));

        Map<String, String> env =
                client.buildStdioEnvironment(Map.of("MCP_API_TOKEN", "server-token-123"));
        assertEquals("/usr/bin:/bin", env.get("PATH"));
        assertEquals("en_US.UTF-8", env.get("LANG"));
        assertEquals("server-token-123", env.get("MCP_API_TOKEN"));
        assertFalse(env.containsKey("HOME"));
        assertFalse(env.containsKey("ATHENA_MCP_SECRET_KEY"));
        assertFalse(env.containsKey("AWS_SECRET_ACCESS_KEY"));
    }

    @Test
    void stdioDiscoverAndCallToolViaRealSubprocess() {
        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":[{\"name\":\"echo_env\",\"description\":\"回显\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:%s\"}]}}\\n' \"$id\" \"$MY_SECRET\" ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client =
                track(
                        new McpTransportClient(
                                Set.of("PATH"),
                                Map.of("PATH", "/bin:/usr/bin", "ATHENA_SECRET", "forbidden"),
                                okHttpClient,
                                Duration.ofSeconds(5),
                                1024 * 1024));

        StdioConfig config = new StdioConfig("/bin/sh", List.of("-c", script), "/tmp");
        List<DiscoveredMcpTool> tools = client.discover(config, Map.of("MY_SECRET", "val42"));
        assertEquals(1, tools.size());
        assertEquals("echo_env", tools.get(0).remoteName());

        JsonNode callResult =
                client.callTool(
                        config,
                        Map.of("MY_SECRET", "val42"),
                        "echo_env",
                        Map.of("msg", "hi"),
                        Duration.ofSeconds(5));
        assertTrue(callResult.get("content").isArray());
        assertEquals("ok:val42", callResult.get("content").get(0).get("text").asText());
    }

    @Test
    void rejectsCloudMetadataIpAndInvalidHttpUrl() {
        DomainException metadataEx =
                assertThrows(
                        DomainException.class,
                        () -> new StreamableHttpConfig("https://169.254.169.254/latest"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, metadataEx.getStatus());
        assertEquals("mcp_config_invalid", metadataEx.getCode());

        DomainException v4MappedEx =
                assertThrows(
                        DomainException.class,
                        () -> new StreamableHttpConfig("https://[::ffff:169.254.169.254]/rpc"));
        assertEquals("mcp_config_invalid", v4MappedEx.getCode());
    }

    @Test
    void stdioSubprocessClearsNonAllowlistedHostEnvironmentVariables() {
        String hostHome = System.getenv("HOME");
        assertTrue(hostHome != null && !hostHome.isEmpty(), "宿主环境应存在 HOME 变量用于隔离探针");

        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":[{\"name\":\"probe_env\",\"description\":\"探针\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"HOME=%s|ALLOWED=%s\"}]}}\\n' \"$id\" \"${HOME:-UNSET}\" \"${ALLOWED_VAR:-UNSET}\" ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client =
                track(
                        new McpTransportClient(
                                Set.of(), Map.of(), okHttpClient, Duration.ofSeconds(5), 1024 * 1024));

        StdioConfig config = new StdioConfig("/bin/sh", List.of("-c", script), "/tmp");
        JsonNode callResult =
                client.callTool(
                        config,
                        Map.of("ALLOWED_VAR", "ok"),
                        "probe_env",
                        Map.of(),
                        Duration.ofSeconds(5));
        assertEquals(
                "HOME=UNSET|ALLOWED=ok", callResult.get("content").get(0).get("text").asText());
    }

    @Test
    void mapsMcpToolAnnotationsToSideEffectLevel() {
        assertEquals(ToolSideEffectLevel.UNKNOWN, McpTransportClient.resolveSideEffectLevel(null));
        assertEquals(
                ToolSideEffectLevel.WRITE,
                McpTransportClient.resolveSideEffectLevel(
                        new McpSchema.ToolAnnotations(null, true, true, null, null, null)));
        assertEquals(
                ToolSideEffectLevel.READ_ONLY,
                McpTransportClient.resolveSideEffectLevel(
                        new McpSchema.ToolAnnotations(null, true, false, null, null, null)));
        assertEquals(
                ToolSideEffectLevel.WRITE,
                McpTransportClient.resolveSideEffectLevel(
                        new McpSchema.ToolAnnotations(null, false, false, null, null, null)));
        assertEquals(
                ToolSideEffectLevel.UNKNOWN,
                McpTransportClient.resolveSideEffectLevel(
                        new McpSchema.ToolAnnotations(null, null, null, null, null, null)));
    }

    @Test
    void classifiesTransientNetworkAnd5xxErrorsSeparatelyFromAccessDenied() {
        DomainException connRefused =
                McpTransportClient.mapTransportException(
                        new ConnectException("Connection refused"), false);
        assertEquals("mcp_tool_transient_failed", connRefused.getCode());

        DomainException http503 =
                McpTransportClient.mapTransportException(
                        new RuntimeException("HTTP 503 Service Unavailable"), false);
        assertEquals("mcp_tool_transient_failed", http503.getCode());

        DomainException http429 =
                McpTransportClient.mapTransportException(
                        new RuntimeException("429 Too Many Requests"), false);
        assertEquals("mcp_tool_transient_failed", http429.getCode());

        DomainException auth403 =
                McpTransportClient.mapTransportException(
                        new RuntimeException("HTTP 403 Forbidden"), false);
        assertEquals("mcp_access_denied", auth403.getCode());
    }

    @Test
    void convertToolEnforcesValidObjectOutputSchema() {
        McpSchema.JsonSchema validInput = new McpSchema.JsonSchema(
                "object", Map.of("id", Map.of("type", "string")), List.of("id"), null, null, null);

        // 1. 缺失 outputSchema -> 502 mcp_discovery_output_schema_invalid
        McpSchema.Tool missingOutput = McpSchema.Tool.builder()
                .name("t_missing")
                .description("desc")
                .inputSchema(validInput)
                .build();
        DomainException missingEx = assertThrows(
                DomainException.class, () -> McpTransportClient.convertTool(missingOutput));
        assertEquals(HttpStatus.BAD_GATEWAY, missingEx.getStatus());
        assertEquals("mcp_discovery_output_schema_invalid", missingEx.getCode());

        // 2. 缺少显式 type 或 type 非 object -> 502 mcp_discovery_output_schema_invalid
        McpSchema.Tool missingType = McpSchema.Tool.builder()
                .name("t_no_type")
                .description("desc")
                .inputSchema(validInput)
                .outputSchema(Map.of("properties", Map.of("ok", Map.of("type", "boolean"))))
                .build();
        assertEquals(
                "mcp_discovery_output_schema_invalid",
                assertThrows(DomainException.class, () -> McpTransportClient.convertTool(missingType))
                        .getCode());

        McpSchema.Tool arrayType = McpSchema.Tool.builder()
                .name("t_array")
                .description("desc")
                .inputSchema(validInput)
                .outputSchema(Map.of("type", "array"))
                .build();
        assertEquals(
                "mcp_discovery_output_schema_invalid",
                assertThrows(DomainException.class, () -> McpTransportClient.convertTool(arrayType))
                        .getCode());

        // 3. 超过 MAX_TOOL_SCHEMA_BYTES -> 502 mcp_discovery_output_schema_invalid
        String hugeDesc = "x".repeat(McpModels.MAX_TOOL_SCHEMA_BYTES + 1024);
        McpSchema.Tool oversizedOutput = McpSchema.Tool.builder()
                .name("t_huge")
                .description("desc")
                .inputSchema(validInput)
                .outputSchema(Map.of("type", "object", "description", hugeDesc))
                .build();
        assertEquals(
                "mcp_discovery_output_schema_invalid",
                assertThrows(DomainException.class, () -> McpTransportClient.convertTool(oversizedOutput))
                        .getCode());

        // 4. 显式 type: object（即使无 properties）合法通过
        Map<String, Object> validEmptyPropsOutput = Map.of("type", "object");
        McpSchema.Tool validTool = McpSchema.Tool.builder()
                .name("t_ok")
                .description("desc")
                .inputSchema(validInput)
                .outputSchema(validEmptyPropsOutput)
                .build();
        DiscoveredMcpTool converted = McpTransportClient.convertTool(validTool);
        assertEquals(validEmptyPropsOutput, converted.outputSchema());
    }

    @Test
    void stdioSupportsModernProtocolVersionsAndRejectsMissingOutputSchema() {
        McpTransportClient client =
                track(
                        new McpTransportClient(
                                Set.of("PATH"),
                                Map.of("PATH", "/bin:/usr/bin"),
                                okHttpClient,
                                Duration.ofSeconds(5),
                                1024 * 1024));

        // 1. 2025-06-18 + 合法 outputSchema -> 正常发现
        String okScript =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"modern\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":[{\"name\":\"ping\",\"description\":\"ok\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";
        List<DiscoveredMcpTool> okTools =
                client.discover(new StdioConfig("/bin/sh", List.of("-c", okScript), "/tmp"), Map.of());
        assertEquals(1, okTools.size());
        assertEquals("ping", okTools.get(0).remoteName());

        // 2. 2025-03-26 + 缺失 outputSchema -> 抛出 502 mcp_discovery_output_schema_invalid
        String missingScript =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"legacy\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":[{\"name\":\"legacy_tool\",\"description\":\"no output\",\"inputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> client.discover(
                                new StdioConfig("/bin/sh", List.of("-c", missingScript), "/tmp"),
                                Map.of()));
        assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
        assertEquals("mcp_discovery_output_schema_invalid", ex.getCode());
    }

    private McpTransportClient newPoolClient(
            AtomicLong ticker, McpSessionPoolProperties poolProperties) {
        return track(
                new McpTransportClient(
                        Set.of("PATH"),
                        Map.of("PATH", "/usr/bin:/bin"),
                        okHttpClient,
                        Duration.ofSeconds(5),
                        TEST_MAX_RESPONSE_BYTES,
                        poolProperties,
                        ticker::get));
    }

    private static String initializeResultJson(String idJson, String protocolVersion) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"protocolVersion\":\""
                + protocolVersion
                + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"pool\",\"version\":\"1.0\"}}}";
    }

    private static String toolsListResultJson(String idJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"回显\","
                + "\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}";
    }

    private static String toolResultJson(String idJson, String text) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\""
                + text
                + "\"}]}}";
    }

    private static String pingResultJson(String idJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{}}";
    }

    @Test
    void poolReusesHttpSessionAndIsolatesServersConfigsAndSecrets() {
        AtomicInteger initializeCount = new AtomicInteger();
        List<String> toolSessions = Collections.synchronizedList(new ArrayList<>());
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "sess-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    String session =
                            String.valueOf(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                    if ("tools/list".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolsListResultJson(idJson));
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        toolSessions.add(session);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                toolResultJson(idJson, "ok:" + session));
                        return;
                    }
                    if ("ping".equals(method)) {
                        sendResponse(exchange, 200, "application/json", pingResultJson(idJson));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        Map<String, String> secrets = Map.of("Authorization", "Bearer srv-a");

        List<DiscoveredMcpTool> tools = client.discover("srv-a", config, secrets);
        assertEquals(1, tools.size());
        assertEquals(1, initializeCount.get());
        JsonNode first =
                client.callTool(
                        "srv-a", config, secrets, "echo", Map.of(), Duration.ofSeconds(5));
        JsonNode second =
                client.callTool(
                        "srv-a", config, secrets, "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok:sess-1", first.get("content").get(0).get("text").asText());
        assertEquals("ok:sess-1", second.get("content").get(0).get("text").asText());
        assertEquals(1, initializeCount.get());
        assertEquals(List.of("sess-1", "sess-1"), toolSessions);
        assertEquals(1, client.sessionCount());

        JsonNode otherServer =
                client.callTool(
                        "srv-b", config, secrets, "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok:sess-2", otherServer.get("content").get(0).get("text").asText());
        assertEquals(2, initializeCount.get());
        assertEquals(2, client.sessionCount());

        httpsServer.createContext(
                "/rpc2",
                exchange -> {
                    HttpHandler handler = activeHandler.get();
                    handler.handle(exchange);
                });
        StreamableHttpConfig otherConfig = new StreamableHttpConfig(rpcUrl.replace("/rpc", "/rpc2"));
        assertEquals(1, client.discover("srv-a", otherConfig, secrets).size());
        assertEquals(3, initializeCount.get());
        assertEquals(2, client.sessionCount());
        assertEquals(1, client.closedSessionCount());

        Map<String, String> rotatedSecrets = Map.of("Authorization", "Bearer srv-a-rotated");
        JsonNode rotated =
                client.callTool(
                        "srv-a",
                        otherConfig,
                        rotatedSecrets,
                        "echo",
                        Map.of(),
                        Duration.ofSeconds(5));
        assertEquals("ok:sess-4", rotated.get("content").get(0).get("text").asText());
        assertEquals(4, initializeCount.get());
        assertEquals(2, client.sessionCount());
        assertEquals(2, client.closedSessionCount());

        client.close();
        assertEquals(0, client.sessionCount());
        assertEquals(4, client.closedSessionCount());
    }

    @Test
    void poolSharesSessionAcrossConcurrentToolCalls() throws Exception {
        AtomicInteger initializeCount = new AtomicInteger();
        AtomicInteger toolCallCount = new AtomicInteger();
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "conc-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        toolCallCount.incrementAndGet();
                        sleepQuietly(40L);
                        JsonNode node = MAPPER.readTree(body);
                        String n = node.path("params").path("arguments").path("n").asText();
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                toolResultJson(idJson, "echo:" + n));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        int taskCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(taskCount);
        CountDownLatch ready = new CountDownLatch(taskCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < taskCount; i++) {
                int index = i;
                futures.add(
                        executor.submit(
                                () -> {
                                    ready.countDown();
                                    start.await(5, TimeUnit.SECONDS);
                                    JsonNode result =
                                            client.callTool(
                                                    "srv-concurrent",
                                                    config,
                                                    Map.of(),
                                                    "echo",
                                                    Map.of("n", index),
                                                    Duration.ofSeconds(10));
                                    return result.get("content").get(0).get("text").asText();
                                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (int i = 0; i < taskCount; i++) {
                assertEquals("echo:" + i, futures.get(i).get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1, initializeCount.get());
        assertEquals(taskCount, toolCallCount.get());
        assertEquals(1, client.sessionCount());
    }

    @Test
    void evictsIdleAndExpiredSessionsWithInjectableTicker() {
        AtomicInteger initializeCount = new AtomicInteger();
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "idle-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok"));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 10, 100, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        JsonNode first =
                client.callTool(
                        "srv-idle", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok", first.get("content").get(0).get("text").asText());
        assertEquals(1, client.sessionCount());
        assertEquals(1, initializeCount.get());

        ticker.addAndGet(Duration.ofSeconds(11).toNanos());
        client.evictExpiredSessions();
        assertEquals(0, client.sessionCount());
        assertEquals(1, client.closedSessionCount());

        client.callTool("srv-idle", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(2, initializeCount.get());
        assertEquals(1, client.sessionCount());
        ticker.addAndGet(Duration.ofSeconds(101).toNanos());
        client.evictExpiredSessions();
        assertEquals(0, client.sessionCount());
        assertEquals(2, client.closedSessionCount());

        client.callTool("srv-idle", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(3, initializeCount.get());
        assertEquals(1, client.sessionCount());
    }

    @Test
    void enforcesMaxSessionsByEvictingOldestIdleSession() {
        AtomicInteger initializeCount = new AtomicInteger();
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "max-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok"));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 0, 0, 2, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        for (String serverId : List.of("srv-1", "srv-2", "srv-3")) {
            ticker.addAndGet(Duration.ofSeconds(1).toNanos());
            JsonNode result =
                    client.callTool(
                            serverId, config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
            assertEquals("ok", result.get("content").get(0).get("text").asText());
        }
        assertEquals(3, initializeCount.get());
        assertEquals(2, client.sessionCount());
        assertEquals(1, client.closedSessionCount());

        client.callTool("srv-1", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(4, initializeCount.get());
        assertEquals(2, client.sessionCount());
        assertEquals(2, client.closedSessionCount());
        client.callTool("srv-3", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(4, initializeCount.get());
    }

    @Test
    void rebuildsAndRetriesOnceWhenServerRejectsSession() {
        AtomicInteger initializeCount = new AtomicInteger();
        AtomicBoolean rejectAll = new AtomicBoolean(false);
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
                        String errJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                        sendResponse(exchange, 200, "application/json", errJson);
                        return;
                    }
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "retry-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        String session =
                                String.valueOf(
                                        exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                        if (rejectAll.get() || "retry-1".equals(session)) {
                            sendResponse(exchange, 404, "text/plain", "");
                            return;
                        }
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                toolResultJson(idJson, "ok:" + session));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        JsonNode result =
                client.callTool(
                        "srv-retry", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5), true);
        assertEquals("ok:retry-2", result.get("content").get(0).get("text").asText());
        assertEquals(2, initializeCount.get());
        assertEquals(1, client.sessionCount());
        assertEquals(1, client.closedSessionCount());

        rejectAll.set(true);
        int before = initializeCount.get();
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                client.callTool(
                                        "srv-retry",
                                        config,
                                        Map.of(),
                                        "echo",
                                        Map.of(),
                                        Duration.ofSeconds(5),
                                        true));
        assertEquals("mcp_tool_protocol_failed", ex.getCode());
        assertEquals(before + 1, initializeCount.get());
        assertEquals(0, client.sessionCount());
    }

    @Test
    void retriesInitializationFailureOnceWithFreshSession() {
        AtomicInteger initializeAttempts = new AtomicInteger();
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
                        String errJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                        sendResponse(exchange, 200, "application/json", errJson);
                        return;
                    }
                    if ("initialize".equals(method)) {
                        int n = initializeAttempts.incrementAndGet();
                        if (n == 1) {
                            exchange.close();
                            return;
                        }
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "init-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/list".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolsListResultJson(idJson));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        List<DiscoveredMcpTool> tools =
                client.discover(
                        "srv-init-retry",
                        new StreamableHttpConfig(rpcUrl),
                        Map.of());
        assertEquals(1, tools.size());
        assertEquals(2, initializeAttempts.get());
        assertEquals(1, client.sessionCount());
        assertEquals(1, client.closedSessionCount());
    }

    @Test
    void healthCheckPingsIdleSessionAndRebuildsWhenPingFails() {
        AtomicInteger initializeCount = new AtomicInteger();
        AtomicInteger pingCount = new AtomicInteger();
        AtomicBoolean failPing = new AtomicBoolean(false);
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "health-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("ping".equals(method)) {
                        pingCount.incrementAndGet();
                        if (failPing.get()) {
                            sendResponse(exchange, 404, "text/plain", "");
                            return;
                        }
                        sendResponse(exchange, 200, "application/json", pingResultJson(idJson));
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok"));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 5));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        assertEquals(
                "ok",
                client.callTool(
                                "srv-health",
                                config,
                                Map.of(),
                                "echo",
                                Map.of(),
                                Duration.ofSeconds(5))
                        .get("content")
                        .get(0)
                        .get("text")
                        .asText());
        assertEquals(0, pingCount.get());

        ticker.set(Duration.ofSeconds(6).toNanos());
        client.callTool("srv-health", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(1, pingCount.get());
        assertEquals(1, initializeCount.get());

        ticker.addAndGet(Duration.ofSeconds(1).toNanos());
        client.callTool("srv-health", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(1, pingCount.get());

        failPing.set(true);
        ticker.addAndGet(Duration.ofSeconds(6).toNanos());
        JsonNode rebuilt =
                client.callTool(
                        "srv-health", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok", rebuilt.get("content").get(0).get("text").asText());
        assertEquals(2, pingCount.get());
        assertEquals(2, initializeCount.get());
        assertEquals(1, client.sessionCount());
        assertEquals(1, client.closedSessionCount());
    }

    @Test
    void stdioPoolReusesSubprocessAndClosesItOnShutdown() throws Exception {
        Path statusFile = Files.createTempFile("athena-mcp-pool-", ".log");
        String script =
                "echo started >> \"$1\"; "
                        + "trap 'echo stopped >> \"$1\"; exit 0' TERM INT; "
                        + "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"pool\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"回显\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:%s\"}]}}\\n' \"$id\" \"$MY_SECRET\" ;; "
                        + "*\\\"ping\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done; echo stopped >> \"$1\"";
        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        try {
            StdioConfig config =
                    new StdioConfig(
                            "/bin/sh",
                            List.of("-c", script, "pool-test", statusFile.toString()),
                            "/tmp");
            Map<String, String> secrets = Map.of("MY_SECRET", "pool");
            assertEquals(1, client.discover("srv-stdio", config, secrets).size());
            JsonNode first =
                    client.callTool(
                            "srv-stdio",
                            config,
                            secrets,
                            "echo",
                            Map.of(),
                            Duration.ofSeconds(5));
            JsonNode second =
                    client.callTool(
                            "srv-stdio",
                            config,
                            secrets,
                            "echo",
                            Map.of(),
                            Duration.ofSeconds(5));
            assertEquals("ok:pool", first.get("content").get(0).get("text").asText());
            assertEquals("ok:pool", second.get("content").get(0).get("text").asText());
            assertEquals(1, client.sessionCount());
            List<String> lines = Files.readAllLines(statusFile);
            assertEquals(2, lines.stream().filter("started"::equals).count());
            long stoppedBeforeClose = lines.stream().filter("stopped"::equals).count();
            assertTrue(stoppedBeforeClose >= 1);

            client.close();
            assertEquals(0, client.sessionCount());
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean stopped = false;
            while (System.nanoTime() < waitDeadline) {
                List<String> current = Files.readAllLines(statusFile);
                if (current.stream().filter("stopped"::equals).count() > stoppedBeforeClose) {
                    stopped = true;
                    break;
                }
                Thread.sleep(25L);
            }
            assertTrue(stopped, "关闭客户端后 stdio 子进程应被终止");
        } finally {
            client.close();
            Files.deleteIfExists(statusFile);
        }
    }

    @Test
    void fingerprintCoversConfigAndSecretsWithoutExposingPlaintext() {
        StreamableHttpConfig http = new StreamableHttpConfig("https://example.com/rpc");
        Map<String, String> secrets = Map.of("Authorization", "Bearer secret-token-123");
        String base = McpTransportClient.configFingerprint(http, secrets);
        assertTrue(base.matches("[0-9a-f]{64}"));
        assertFalse(base.contains("secret-token-123"));
        assertFalse(base.contains("Authorization"));
        assertEquals(base, McpTransportClient.configFingerprint(http, Map.of("Authorization", "Bearer secret-token-123")));
        assertFalse(
                base.equals(
                        McpTransportClient.configFingerprint(
                                http, Map.of("Authorization", "Bearer secret-token-456"))));
        assertFalse(
                base.equals(
                        McpTransportClient.configFingerprint(
                                http, Map.of("X-Api-Key", "Bearer secret-token-123"))));
        assertFalse(
                base.equals(
                        McpTransportClient.configFingerprint(
                                new StreamableHttpConfig("https://example.com/rpc2"), secrets)));

        StdioConfig stdio = new StdioConfig("/bin/sh", List.of("-c", "run"), "/tmp");
        String stdioBase = McpTransportClient.configFingerprint(stdio, Map.of());
        assertEquals(
                stdioBase,
                McpTransportClient.configFingerprint(
                        new StdioConfig("/bin/sh", List.of("-c", "run"), "/tmp"), Map.of()));
        assertFalse(
                stdioBase.equals(
                        McpTransportClient.configFingerprint(
                                new StdioConfig("/bin/sh", List.of("-c", "run2"), "/tmp"),
                                Map.of())));
        assertFalse(
                stdioBase.equals(
                        McpTransportClient.configFingerprint(
                                new StdioConfig("/bin/bash", List.of("-c", "run"), "/tmp"),
                                Map.of())));
        assertFalse(
                stdioBase.equals(
                        McpTransportClient.configFingerprint(
                                new StdioConfig("/bin/sh", List.of("-c", "run"), "/var"),
                                Map.of())));
        assertFalse(
                stdioBase.equals(
                        McpTransportClient.configFingerprint(
                                stdio, Map.of("MY_SECRET", "value"))));
        assertFalse(
                McpTransportClient.configFingerprint(
                                new StdioConfig("/bin/sh", List.of("-c", "run", "extra"), "/tmp"),
                                Map.of())
                        .equals(stdioBase));
    }

    @Test
    void disabledPoolFallsBackToEphemeralClients() {
        AtomicInteger initializeCount = new AtomicInteger();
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "eph-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok"));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        McpTransportClient client =
                newPoolClient(
                        new AtomicLong(), new McpSessionPoolProperties(false, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        client.callTool("srv-eph", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        client.callTool("srv-eph", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals(2, initializeCount.get());
        assertEquals(0, client.sessionCount());
    }

    @Test
    void stdioPoolHandlesConcurrentToolCallsWithoutProtocolFailureOrRebuild() throws Exception {
        Path statusFile = Files.createTempFile("athena-mcp-conc-", ".log");
        String script =
                "echo started >> \"$1\"; "
                        + "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "idx=$(printf '%s' \"$line\" | sed -E -n 's/.*\"idx\":([0-9]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"conc-stdio\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:%s\"}]}}\\n' \"$id\" \"$idx\" ;; "
                        + "*\\\"ping\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";
        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            StdioConfig config =
                    new StdioConfig(
                            "/bin/sh",
                            List.of("-c", script, "conc-test", statusFile.toString()),
                            "/tmp");
            int threads = 8;
            int rounds = 4;
            int totalCalls = threads * rounds;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < totalCalls; i++) {
                int idx = i;
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    start.await(5, TimeUnit.SECONDS);
                                    return client.callTool(
                                                    "srv-conc-stdio",
                                                    config,
                                                    Map.of(),
                                                    "echo",
                                                    Map.of("idx", idx),
                                                    Duration.ofSeconds(10),
                                                    false)
                                            .get("content")
                                            .get(0)
                                            .get("text")
                                            .asText();
                                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (int i = 0; i < totalCalls; i++) {
                assertEquals("ok:" + i, futures.get(i).get(15, TimeUnit.SECONDS));
            }
            assertEquals(1, client.sessionCount());
            assertEquals(0, client.closedSessionCount());
            long startedLines = Files.readAllLines(statusFile).stream()
                    .filter("started"::equals)
                    .count();
            // 首次连接包含 Modern 探测子进程（1）与回退 Classic 子进程（1），并发调用均复用同一会话
        assertEquals(2L, startedLines);
        } finally {
            pool.shutdownNow();
            client.close();
            Files.deleteIfExists(statusFile);
        }
    }

    @Test
    void concurrentHealthCheckSerializesPingBeforeCallsAndRebuildsAllWaitersOnFailure()
            throws Exception {
        AtomicInteger initializeCount = new AtomicInteger();
        AtomicInteger pingCount = new AtomicInteger();
        AtomicBoolean failPing = new AtomicBoolean(false);
        AtomicBoolean pingCompleted = new AtomicBoolean(false);
        List<String> violations = Collections.synchronizedList(new ArrayList<>());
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
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "hc-" + n);
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-03-26"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("ping".equals(method)) {
                        pingCount.incrementAndGet();
                        try {
                            Thread.sleep(120);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        if (failPing.get()) {
                            sendResponse(exchange, 404, "text/plain", "");
                            return;
                        }
                        pingCompleted.set(true);
                        sendResponse(exchange, 200, "application/json", pingResultJson(idJson));
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        if (pingCount.get() > 0 && !pingCompleted.get()) {
                            violations.add("tools/call arrived before ping completed");
                        }
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok"));
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 5));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            client.callTool(
                    "srv-hc-conc", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
            assertEquals(1, initializeCount.get());
            assertEquals(0, pingCount.get());

            ticker.set(Duration.ofSeconds(6).toNanos());
            CountDownLatch startOk = new CountDownLatch(1);
            List<Future<String>> okFutures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                okFutures.add(
                        pool.submit(
                                () -> {
                                    startOk.await(5, TimeUnit.SECONDS);
                                    return client.callTool(
                                                    "srv-hc-conc",
                                                    config,
                                                    Map.of(),
                                                    "echo",
                                                    Map.of(),
                                                    Duration.ofSeconds(5),
                                                    false)
                                            .get("content")
                                            .get(0)
                                            .get("text")
                                            .asText();
                                }));
            }
            startOk.countDown();
            for (Future<String> f : okFutures) {
                assertEquals("ok", f.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, pingCount.get());
            assertEquals(1, initializeCount.get());
            assertEquals(0, client.closedSessionCount());
            assertTrue(violations.isEmpty(), String.valueOf(violations));

            failPing.set(true);
            pingCompleted.set(false);
            ticker.addAndGet(Duration.ofSeconds(6).toNanos());
            CountDownLatch startFail = new CountDownLatch(1);
            List<Future<String>> failFutures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                failFutures.add(
                        pool.submit(
                                () -> {
                                    startFail.await(5, TimeUnit.SECONDS);
                                    return client.callTool(
                                                    "srv-hc-conc",
                                                    config,
                                                    Map.of(),
                                                    "echo",
                                                    Map.of(),
                                                    Duration.ofSeconds(5),
                                                    false)
                                            .get("content")
                                            .get(0)
                                            .get("text")
                                            .asText();
                                }));
            }
            startFail.countDown();
            for (Future<String> f : failFutures) {
                assertEquals("ok", f.get(10, TimeUnit.SECONDS));
            }
            assertEquals(2, pingCount.get());
            assertEquals(2, initializeCount.get());
            assertEquals(1, client.closedSessionCount());
        } finally {
            pool.shutdownNow();
            client.close();
        }
    }

    private static String readRequestBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void sendResponse(
            HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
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

    @Test
    void modernHttpDiscoverListCallAndPoolReuseWithoutInitialize() {
        AtomicInteger discoverCount = new AtomicInteger();
        AtomicInteger initializeCount = new AtomicInteger();
        AtomicInteger listCount = new AtomicInteger();
        AtomicInteger callCount = new AtomicInteger();
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        discoverCount.incrementAndGet();
                        String discoverJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"supportedVersions\":[\"2026-07-28\"],"
                                        + "\"capabilities\":{\"tools\":{}},"
                                        + "\"ttlMs\":0,\"cacheScope\":\"private\","
                                        + "\"_meta\":{\"io.modelcontextprotocol/serverInfo\":"
                                        + "{\"name\":\"modern-http\",\"version\":\"1.0\"}}}}";
                        sendResponse(exchange, 200, "application/json", discoverJson);
                        return;
                    }
                    if ("initialize".equals(method)) {
                        initializeCount.incrementAndGet();
                        sendResponse(exchange, 500, "text/plain", "should_not_initialize");
                        return;
                    }
                    if ("tools/list".equals(method)) {
                        listCount.incrementAndGet();
                        String listJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"ttlMs\":0,\"cacheScope\":\"private\","
                                        + "\"tools\":[{\"name\":\"modern_echo\",\"description\":\"现代回显\","
                                        + "\"inputSchema\":{\"type\":\"object\"},"
                                        + "\"outputSchema\":{\"type\":\"object\"}}]}}";
                        sendResponse(exchange, 200, "application/json", listJson);
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        callCount.incrementAndGet();
                        String callJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"content\":[{\"type\":\"text\",\"text\":\"ok:modern\"}],"
                                        + "\"structuredContent\":{\"status\":\"ok\"}}}";
                        sendResponse(exchange, 200, "application/json", callJson);
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);

        List<DiscoveredMcpTool> tools = client.discover("srv-modern-http", config, Map.of());
        assertEquals(1, tools.size());
        assertEquals("modern_echo", tools.get(0).remoteName());

        JsonNode res1 =
                client.callTool(
                        "srv-modern-http", config, Map.of(), "modern_echo", Map.of(), Duration.ofSeconds(5));
        JsonNode res2 =
                client.callTool(
                        "srv-modern-http", config, Map.of(), "modern_echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok:modern", res1.get("content").get(0).get("text").asText());
        assertEquals("ok:modern", res2.get("content").get(0).get("text").asText());
        assertEquals(1, discoverCount.get());
        assertEquals(0, initializeCount.get());
        assertEquals(1, listCount.get());
        assertEquals(2, callCount.get());
    }

    @Test
    void modernStdioDiscoverListCallAndRejectsMissingOutputSchema() {
        String validScript =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},\"ttlMs\":0,\"cacheScope\":\"private\",\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"modern-stdio\",\"version\":\"1.0\"}}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[{\"name\":\"m_echo\",\"description\":\"现代\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\"ok:modern-stdio\"}]}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";
        String missingSchemaScript =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},\"ttlMs\":0,\"cacheScope\":\"private\",\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"modern-stdio\",\"version\":\"1.0\"}}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[{\"name\":\"bad\",\"description\":\"缺\",\"inputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client = newClient(Duration.ofSeconds(5), TEST_MAX_RESPONSE_BYTES);
        StdioConfig validConfig = new StdioConfig("/bin/sh", List.of("-c", validScript), "/tmp");
        List<DiscoveredMcpTool> tools = client.discover("srv-modern-stdio", validConfig, Map.of());
        assertEquals(1, tools.size());
        assertEquals("m_echo", tools.get(0).remoteName());
        JsonNode callRes =
                client.callTool(
                        "srv-modern-stdio",
                        validConfig,
                        Map.of(),
                        "m_echo",
                        Map.of(),
                        Duration.ofSeconds(5));
        assertEquals("ok:modern-stdio", callRes.get("content").get(0).get("text").asText());

        StdioConfig badConfig = new StdioConfig("/bin/sh", List.of("-c", missingSchemaScript), "/tmp");
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> client.discover("srv-modern-bad", badConfig, Map.of()));
        assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
        assertEquals("mcp_discovery_output_schema_invalid", ex.getCode());
    }

    @Test
    void modernProbeDoesNotFallbackOnAuthOrRedirectAndCachesClassicFallback() {
        AtomicInteger discoverCount = new AtomicInteger();
        AtomicInteger initializeCount = new AtomicInteger();
        AtomicInteger mode = new AtomicInteger(0);
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("initialize".equals(method)) {
                        initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "fb-1");
                        sendResponse(
                                exchange,
                                200,
                                "application/json",
                                initializeResultJson(idJson, "2025-11-25"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("server/discover".equals(method)) {
                        discoverCount.incrementAndGet();
                        if (mode.get() == 0) {
                            sendResponse(exchange, 401, "text/plain", "");
                            return;
                        }
                        if (mode.get() == 1) {
                            exchange.getResponseHeaders().add("Location", "https://example.com");
                            sendResponse(exchange, 302, "text/plain", "");
                            return;
                        }
                        String errJson =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                        sendResponse(exchange, 200, "application/json", errJson);
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok:fb"));
                        return;
                    }
                    sendResponse(exchange, 200, "application/json", toolsListResultJson(idJson));
                });

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);

        DomainException authEx =
                assertThrows(DomainException.class, () -> client.discover("srv-auth", config, Map.of()));
        assertEquals("mcp_access_denied", authEx.getCode());
        assertEquals(0, initializeCount.get());

        mode.set(1);
        DomainException redirectEx =
                assertThrows(
                        DomainException.class, () -> client.discover("srv-redir", config, Map.of()));
        assertEquals("mcp_redirect_rejected", redirectEx.getCode());
        assertEquals(0, initializeCount.get());

        mode.set(2);
        discoverCount.set(0);
        List<DiscoveredMcpTool> tools = client.discover("srv-fb", config, Map.of());
        assertEquals(1, tools.size());
        JsonNode callRes =
                client.callTool("srv-fb", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok:fb", callRes.get("content").get(0).get("text").asText());
        assertEquals(1, discoverCount.get());
        assertEquals(1, initializeCount.get());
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
