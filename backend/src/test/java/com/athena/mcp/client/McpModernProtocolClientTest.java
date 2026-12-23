package com.athena.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class McpModernProtocolClientTest {

    private static final int TEST_MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path tlsTempDir;
    private static Path pemCertPath;
    private static Path pemKeyPath;
    private static SSLContext serverSslContext;
    private static SSLSocketFactory sslSocketFactory;
    private static X509TrustManager trustManager;

    private HttpsServer httpsServer;
    private final AtomicReference<HttpHandler> activeHandler = new AtomicReference<>();
    private final List<McpTransportClient> createdClients = new ArrayList<>();
    private OkHttpClient okHttpClient;
    private String rpcUrl;

    @BeforeAll
    static void initTestTlsAndPem() throws Exception {
        tlsTempDir = Files.createTempDirectory("athena-mcp-modern-tls-");
        Path ksPath = tlsTempDir.resolve("server.p12");
        pemCertPath = tlsTempDir.resolve("cert.pem");
        pemKeyPath = tlsTempDir.resolve("key.pem");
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
        Certificate cert = ks.getCertificate("localhost");
        Key key = ks.getKey("localhost", "changeit".toCharArray());
        Files.writeString(pemCertPath, toPem("CERTIFICATE", cert.getEncoded()), StandardCharsets.UTF_8);
        Files.writeString(pemKeyPath, toPem("PRIVATE KEY", key.getEncoded()), StandardCharsets.UTF_8);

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
    }

    @AfterAll
    static void cleanupTlsTempDir() throws IOException {
        if (tlsTempDir == null) {
            return;
        }
        try (var stream = Files.walk(tlsTempDir)) {
            stream.sorted((a, b) -> b.compareTo(a))
                    .forEach(
                            p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException ignored) {
                                    // 清理测试临时目录失败时继续
                                }
                            });
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        httpsServer = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(serverSslContext));
        httpsServer.setExecutor(Executors.newCachedThreadPool());
        httpsServer.createContext(
                "/mcp",
                exchange -> {
                    HttpHandler handler = activeHandler.get();
                    if (handler != null) {
                        handler.handle(exchange);
                    } else {
                        sendResponse(exchange, 404, "text/plain", "");
                    }
                });
        httpsServer.start();
        int port = httpsServer.getAddress().getPort();
        rpcUrl = "https://127.0.0.1:" + port + "/mcp";
        okHttpClient = new OkHttpClient.Builder().sslSocketFactory(sslSocketFactory, trustManager).build();
    }

    @AfterEach
    void tearDown() {
        for (McpTransportClient client : createdClients) {
            client.close();
        }
        createdClients.clear();
        if (httpsServer != null) {
            httpsServer.stop(0);
        }
    }

    @Test
    void fallsBackToClassicWhenModernDiscoverDoesNotInclude2026Version() {
        AtomicInteger discoverCount = new AtomicInteger();
        AtomicInteger initializeCount = new AtomicInteger();
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        discoverCount.incrementAndGet();
                        String oldDiscover =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"resultType\":\"complete\","
                                        + "\"supportedVersions\":[\"2025-11-25\"],"
                                        + "\"capabilities\":{\"tools\":{}},\"ttlMs\":0,\"cacheScope\":\"private\"}}";
                        sendResponse(exchange, 200, "application/json", oldDiscover);
                        return;
                    }
                    if ("initialize".equals(method)) {
                        initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "classic-fb-1");
                        sendResponse(exchange, 200, "application/json", classicInitJson(idJson, "2025-11-25"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        sendResponse(exchange, 200, "application/json", toolResultJson(idJson, "ok:classic-fb"));
                        return;
                    }
                    sendResponse(exchange, 200, "application/json", toolsListJson(idJson, false));
                });

        McpTransportClient client = newClient(Duration.ofSeconds(5), TEST_MAX_RESPONSE_BYTES);
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        List<DiscoveredMcpTool> tools = client.discover("srv-p05", config, Map.of());
        assertEquals(1, tools.size());
        JsonNode res =
                client.callTool("srv-p05", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok:classic-fb", res.get("content").get(0).get("text").asText());
        assertEquals(1, discoverCount.get());
        assertEquals(1, initializeCount.get());
    }

    @Test
    void rejectsModernInputRequiredToolOutcome() {
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        sendResponse(exchange, 200, "application/json", modernDiscoverJson(idJson));
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        String inputRequired =
                                "{\"jsonrpc\":\"2.0\",\"id\":"
                                        + idJson
                                        + ",\"result\":{\"resultType\":\"input_required\","
                                        + "\"inputRequests\":{},\"requestState\":\"st-1\"}}";
                        sendResponse(exchange, 200, "application/json", inputRequired);
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        McpTransportClient client = newClient(Duration.ofSeconds(5), TEST_MAX_RESPONSE_BYTES);
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> client.callTool("srv-p06", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5)));
        assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
        assertEquals("mcp_tool_protocol_failed", ex.getCode());
    }

    @Test
    void classicStdioNegotiates20251125Protocol() {
        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"classic-1125\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"回显\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:2025-11-25\"}]}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client = newClient(Duration.ofSeconds(5), TEST_MAX_RESPONSE_BYTES);
        StdioConfig config = new StdioConfig("/bin/sh", List.of("-c", script), "/tmp");
        List<DiscoveredMcpTool> tools = client.discover("srv-p07", config, Map.of());
        assertEquals(1, tools.size());
        JsonNode res =
                client.callTool("srv-p07", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("ok:2025-11-25", res.get("content").get(0).get("text").asText());
    }

    @Test
    void sharesSingleHttpSessionAcrossConcurrentUsersAndIsolatesArguments() throws Exception {
        AtomicInteger discoverCount = new AtomicInteger();
        AtomicInteger initializeCount = new AtomicInteger();
        List<String> classicSessions = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Boolean> modernMode = new AtomicReference<>(true);
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        discoverCount.incrementAndGet();
                        if (Boolean.TRUE.equals(modernMode.get())) {
                            sendResponse(exchange, 200, "application/json", modernDiscoverJson(idJson));
                        } else {
                            sendResponse(exchange, 200, "application/json", methodNotFoundJson(idJson));
                        }
                        return;
                    }
                    if ("initialize".equals(method)) {
                        initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "shared-sess-1");
                        sendResponse(exchange, 200, "application/json", classicInitJson(idJson, "2025-11-25"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        if (Boolean.FALSE.equals(modernMode.get())) {
                            classicSessions.add(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                        }
                        JsonNode req = MAPPER.readTree(body);
                        String opId = req.path("params").path("arguments").path("operator_id").asText();
                        String respJson =
                                Boolean.TRUE.equals(modernMode.get())
                                        ? modernToolResultJson(idJson, opId)
                                        : toolResultJson(idJson, opId);
                        sendResponse(exchange, 200, "application/json", respJson);
                        return;
                    }
                    sendResponse(exchange, 200, "application/json", toolsListJson(idJson, modernMode.get()));
                });

        McpTransportClient client =
                newPoolClient(new AtomicLong(), new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);

        runConcurrentOperatorCalls(client, "srv-c02-modern", config, 8);
        assertEquals(1, discoverCount.get());
        assertEquals(0, initializeCount.get());

        modernMode.set(false);
        discoverCount.set(0);
        runConcurrentOperatorCalls(client, "srv-c02-classic", config, 8);
        assertEquals(1, discoverCount.get());
        assertEquals(1, initializeCount.get());
        assertEquals(8, classicSessions.size());
        assertEquals(Set.of("shared-sess-1"), new HashSet<>(classicSessions));
    }

    @Test
    void doesNotAutoRetryNonIdempotentCallWhenServerRejectsSession() {
        AtomicInteger initializeCount = new AtomicInteger();
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        sendResponse(exchange, 200, "application/json", methodNotFoundJson(idJson));
                        return;
                    }
                    if ("initialize".equals(method)) {
                        int n = initializeCount.incrementAndGet();
                        exchange.getResponseHeaders().add("Mcp-Session-Id", "no-retry-" + n);
                        sendResponse(exchange, 200, "application/json", classicInitJson(idJson, "2025-11-25"));
                        return;
                    }
                    if ("notifications/initialized".equals(method)) {
                        sendResponse(exchange, 202, "text/plain", "");
                        return;
                    }
                    sendResponse(exchange, 404, "text/plain", "");
                });

        McpTransportClient client =
                newPoolClient(new AtomicLong(), new McpSessionPoolProperties(true, 300, 1800, 64, 0));
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> client.callTool("srv-c07", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5)));
        assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
        assertEquals("mcp_tool_protocol_failed", ex.getCode());
        assertEquals(1, initializeCount.get());
        assertEquals(0, client.sessionCount());
        assertEquals(1, client.closedSessionCount());
    }

    @Test
    void modernStdioHealthCheckRebuildsAfterSubprocessCrash() throws Exception {
        Path startsFile = Files.createTempFile("athena-modern-crash-", ".log");
        String script =
                "echo started >> '"
                        + startsFile
                        + "'; "
                        + "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},\"ttlMs\":0,\"cacheScope\":\"private\",\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"crash-srv\",\"version\":\"1.0\"}}}}\\n' \"$id\" ;; "
                        + "*\\\"crash_after_reply\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\"ok:before-crash\"}]}}\\n' \"$id\"; exit 0 ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\"ok:recovered\"}]}}\\n' \"$id\" ;; "
                        + "esac; "
                        + "done";

        AtomicLong ticker = new AtomicLong();
        McpTransportClient client =
                newPoolClient(ticker, new McpSessionPoolProperties(true, 300, 1800, 64, 10));
        StdioConfig config = new StdioConfig("/bin/sh", List.of("-c", script), "/tmp");
        try {
            JsonNode first =
                    client.callTool(
                            "srv-c08", config, Map.of(), "crash_after_reply", Map.of(), Duration.ofSeconds(5));
            assertEquals("ok:before-crash", first.get("content").get(0).get("text").asText());
            Thread.sleep(150L);
            ticker.addAndGet(TimeUnit.SECONDS.toNanos(11));

            JsonNode second =
                    client.callTool(
                            "srv-c08", config, Map.of(), "echo", Map.of(), Duration.ofSeconds(5));
            assertEquals("ok:recovered", second.get("content").get(0).get("text").asText());
            assertEquals(2L, Files.readAllLines(startsFile).stream().filter("started"::equals).count());
        } finally {
            client.close();
            Files.deleteIfExists(startsFile);
        }
    }

    @Test
    void rejectsOversizedModernHttpResponse() {
        String largePadding = "x".repeat(4096);
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("server/discover".equals(method)) {
                        sendResponse(exchange, 200, "application/json", modernDiscoverJson(idJson));
                        return;
                    }
                    String bigToolsJson =
                            "{\"jsonrpc\":\"2.0\",\"id\":"
                                    + idJson
                                    + ",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\","
                                    + "\"tools\":[{\"name\":\"big\",\"description\":\""
                                    + largePadding
                                    + "\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}";
                    sendResponse(exchange, 200, "application/json", bigToolsJson);
                });

        McpTransportClient client = newClient(Duration.ofSeconds(5), 2048);
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        DomainException ex =
                assertThrows(DomainException.class, () -> client.discover("srv-s03", config, Map.of()));
        assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
        assertEquals("mcp_discovery_result_invalid", ex.getCode());
    }

    @Test
    void modernStdioIsolatesNonAllowlistedHostEnvironmentVariables() {
        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},\"ttlMs\":0,\"cacheScope\":\"private\",\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"env-srv\",\"version\":\"1.0\"}}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\"%s|%s\"}]}}\\n' \"$id\" \"$AWS_SECRET_ACCESS_KEY\" \"$MY_KEY\" ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client =
                track(
                        new McpTransportClient(
                                Set.of("PATH"),
                                Map.of("PATH", "/bin:/usr/bin", "AWS_SECRET_ACCESS_KEY", "leak"),
                                okHttpClient,
                                Duration.ofSeconds(5),
                                TEST_MAX_RESPONSE_BYTES));
        StdioConfig config = new StdioConfig("/bin/sh", List.of("-c", script), "/tmp");
        JsonNode res =
                client.callTool(
                        "srv-s05", config, Map.of("MY_KEY", "allowed"), "echo", Map.of(), Duration.ofSeconds(5));
        assertEquals("|allowed", res.get("content").get(0).get("text").asText());
    }

    @Test
    void modernProbeTimeoutDoesNotFallbackToClassic() {
        AtomicInteger initializeCount = new AtomicInteger();
        activeHandler.set(
                exchange -> {
                    String body = readRequestBody(exchange);
                    String method = extractJsonRpcMethod(body);
                    String idJson = extractJsonRpcId(body);
                    if ("initialize".equals(method)) {
                        initializeCount.incrementAndGet();
                        sendResponse(exchange, 200, "application/json", classicInitJson(idJson, "2025-11-25"));
                        return;
                    }
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    sendResponse(exchange, 200, "application/json", methodNotFoundJson(idJson));
                });

        McpTransportClient client = newClient(Duration.ofMillis(600), TEST_MAX_RESPONSE_BYTES);
        StreamableHttpConfig config = new StreamableHttpConfig(rpcUrl);
        DomainException ex =
                assertThrows(DomainException.class, () -> client.discover("srv-s06", config, Map.of()));
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, ex.getStatus());
        assertEquals("mcp_discovery_timeout", ex.getCode());
        assertEquals(0, initializeCount.get());
    }

    @Test
    void endToEndModernStdioWithPythonRecruitmentAndPayrollServers() throws Exception {
        String python = resolvePython3();
        Path repoRoot = resolveRepoRoot();
        Path tmpDir = Files.createTempDirectory("athena-mcp-py-stdio-");
        McpTransportClient client =
                track(
                        new McpTransportClient(
                                Set.of("PATH"),
                                System.getenv(),
                                okHttpClient,
                                Duration.ofSeconds(15),
                                TEST_MAX_RESPONSE_BYTES));
        try {
            StdioConfig recConfig =
                    new StdioConfig(
                            python,
                            List.of(
                                    "-m",
                                    "mcp_servers.enterprise_recruitment.mcp_server",
                                    "--profile",
                                    "recruiter",
                                    "--state-file",
                                    tmpDir.resolve("rec.db").toString()),
                            repoRoot.toString());
            List<DiscoveredMcpTool> recTools = client.discover("py-rec-stdio", recConfig, Map.of());
            assertEquals(9, recTools.size());
            JsonNode recCall =
                    client.callTool(
                            "py-rec-stdio",
                            recConfig,
                            Map.of(),
                            "rec_list_requisitions",
                            Map.of("operator_id", "QL0604", "status", "OPEN"),
                            Duration.ofSeconds(15));
            assertTrue(!recCall.path("isError").asBoolean(false));

            StdioConfig payConfig =
                    new StdioConfig(
                            python,
                            List.of(
                                    "-m",
                                    "mcp_servers.enterprise_payroll.mcp_server",
                                    "--profile",
                                    "payroll_audit",
                                    "--state-file",
                                    tmpDir.resolve("pay.db").toString()),
                            repoRoot.toString());
            List<DiscoveredMcpTool> payTools = client.discover("py-pay-stdio", payConfig, Map.of());
            assertEquals(8, payTools.size());
            JsonNode payCall =
                    client.callTool(
                            "py-pay-stdio",
                            payConfig,
                            Map.of(),
                            "pay_list_variance_alerts",
                            Map.of(
                                    "operator_id", "P9001",
                                    "run_id", "RUN-2026-12-HQ",
                                    "severity", "HIGH"),
                            Duration.ofSeconds(15));
            assertTrue(!payCall.path("isError").asBoolean(false));
            JsonNode payload = MAPPER.readTree(payCall.get("content").get(0).get("text").asText());
            assertEquals(6, payload.get("total").asInt());
        } finally {
            client.close();
            deleteDirQuietly(tmpDir);
        }
    }

    @Test
    void endToEndModernStreamableHttpWithPythonRecruitmentServer() throws Exception {
        String python = resolvePython3();
        Path repoRoot = resolveRepoRoot();
        Path tmpDir = Files.createTempDirectory("athena-mcp-py-http-");
        int port = findFreePort();
        Process proc =
                new ProcessBuilder(
                                python,
                                "-m",
                                "mcp_servers.enterprise_recruitment.mcp_server",
                                "--transport",
                                "streamable-http",
                                "--profile",
                                "recruiter",
                                "--host",
                                "127.0.0.1",
                                "--port",
                                Integer.toString(port),
                                "--path",
                                "/mcp",
                                "--state-file",
                                tmpDir.resolve("rec_http.db").toString(),
                                "--tls-cert",
                                pemCertPath.toString(),
                                "--tls-key",
                                pemKeyPath.toString(),
                                "--identity-signing-secret",
                                "test-modern-hmac-secret")
                        .directory(repoRoot.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start();
        McpTransportClient client = newClient(Duration.ofSeconds(15), TEST_MAX_RESPONSE_BYTES);
        try {
            waitForPort(port, Duration.ofSeconds(10));
            StreamableHttpConfig config = new StreamableHttpConfig("https://127.0.0.1:" + port + "/mcp");
            List<DiscoveredMcpTool> tools = client.discover("py-rec-http", config, Map.of());
            assertEquals(9, tools.size());

            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Future<JsonNode>> futures = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    futures.add(
                            pool.submit(
                                    () ->
                                            client.callTool(
                                                    "py-rec-http",
                                                    config,
                                                    Map.of(McpIdentitySigner.SECRET_KEY_SIGNING_SECRET, "test-modern-hmac-secret"),
                                                    "rec_list_requisitions",
                                                    Map.of("operator_id", "QL0604", "status", "OPEN"),
                                                    Duration.ofSeconds(15),
                                                    false,
                                                    "QL0604")));
                }
                for (Future<JsonNode> f : futures) {
                    JsonNode res = f.get(15, TimeUnit.SECONDS);
                    assertTrue(!res.path("isError").asBoolean(false));
                }
            } finally {
                pool.shutdownNow();
            }
        } finally {
            client.close();
            proc.destroyForcibly();
            proc.waitFor(5, TimeUnit.SECONDS);
            deleteDirQuietly(tmpDir);
        }
    }

    private void runConcurrentOperatorCalls(
            McpTransportClient client, String serverId, StreamableHttpConfig config, int count)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String opId = "U100" + i;
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    start.await(5, TimeUnit.SECONDS);
                                    JsonNode res =
                                            client.callTool(
                                                    serverId,
                                                    config,
                                                    Map.of(),
                                                    "echo",
                                                    Map.of("operator_id", opId),
                                                    Duration.ofSeconds(5));
                                    return res.get("content").get(0).get("text").asText();
                                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (int i = 0; i < count; i++) {
                assertEquals("U100" + i, futures.get(i).get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private McpTransportClient newClient(Duration timeout, int maxResponseBytes) {
        return track(
                new McpTransportClient(
                        Set.of("PATH"), System.getenv(), okHttpClient, timeout, maxResponseBytes));
    }

    private McpTransportClient newPoolClient(AtomicLong ticker, McpSessionPoolProperties props) {
        return track(
                new McpTransportClient(
                        Set.of("PATH"),
                        System.getenv(),
                        okHttpClient,
                        Duration.ofSeconds(5),
                        TEST_MAX_RESPONSE_BYTES,
                        props,
                        ticker::get));
    }

    private McpTransportClient track(McpTransportClient client) {
        createdClients.add(client);
        return client;
    }

    private static String modernDiscoverJson(String idJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"resultType\":\"complete\","
                + "\"supportedVersions\":[\"2026-07-28\"],"
                + "\"capabilities\":{\"tools\":{}},\"ttlMs\":0,\"cacheScope\":\"private\","
                + "\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"modern\",\"version\":\"1.0\"}}}}";
    }

    private static String classicInitJson(String idJson, String version) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"protocolVersion\":\""
                + version
                + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"classic\",\"version\":\"1.0\"}}}";
    }

    private static String toolsListJson(String idJson, boolean modern) {
        String prefix = modern ? "\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\"," : "";
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{"
                + prefix
                + "\"tools\":[{\"name\":\"echo\",\"description\":\"回显\","
                + "\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]}}";
    }

    private static String toolResultJson(String idJson, String text) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\""
                + text
                + "\"}]}}";
    }

    private static String modernToolResultJson(String idJson, String text) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\""
                + text
                + "\"}]}}";
    }

    private static String methodNotFoundJson(String idJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + idJson
                + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
    }

    private static String resolvePython3() {
        for (String candidate : List.of("/opt/homebrew/bin/python3", "/usr/local/bin/python3", "/usr/bin/python3")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return candidate;
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(":")) {
                Path p = Path.of(dir, "python3");
                if (Files.isExecutable(p)) {
                    return p.toAbsolutePath().toString();
                }
            }
        }
        throw new IllegalStateException("python3 executable not found");
    }

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        return "backend".equals(cwd.getFileName().toString()) ? cwd.getParent() : cwd;
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return ss.getLocalPort();
        }
    }

    private static void waitForPort(int port, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException ignored) {
                Thread.sleep(100L);
            }
        }
        throw new IllegalStateException("Python HTTPS MCP server did not start on port " + port);
    }

    private static void deleteDirQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a))
                    .forEach(
                            p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException ignored) {
                                    // 清理测试临时文件失败时继续
                                }
                            });
        } catch (IOException ignored) {
            // 目录已不存在时忽略
        }
    }

    private static String toPem(String type, byte[] der) {
        String encoded = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + encoded + "\n-----END " + type + "-----\n";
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
        if (bytes.length > 0) {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } else {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        }
    }

    private static String extractJsonRpcId(String body) {
        try {
            JsonNode idNode = MAPPER.readTree(body).get("id");
            return idNode != null ? MAPPER.writeValueAsString(idNode) : "null";
        } catch (Exception e) {
            return "1";
        }
    }

    private static String extractJsonRpcMethod(String body) {
        try {
            JsonNode m = MAPPER.readTree(body).get("method");
            return m != null ? m.asText("") : "";
        } catch (Exception e) {
            return "";
        }
    }
}
