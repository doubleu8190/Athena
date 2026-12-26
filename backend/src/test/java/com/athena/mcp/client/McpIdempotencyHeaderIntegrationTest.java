package com.athena.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.athena.common.execution.ExecutionControl;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class McpIdempotencyHeaderIntegrationTest {

    private static SSLContext serverSslContext;
    private static SSLSocketFactory sslSocketFactory;
    private static X509TrustManager trustManager;

    @BeforeAll
    static void initTestTls() throws Exception {
        Path tempDir = Files.createTempDirectory("athena-mcp-idem-tls-");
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
            int exit = proc.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("keytool failed with exit=" + exit);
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

    @Test
    void streamableHttpTransport_forwardsIdempotencyKeyHeader() throws Exception {
        List<String> capturedToolCallKeys = new CopyOnWriteArrayList<>();
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSslContext));
        server.createContext("/mcp", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqNode = reqBytes.length == 0
                    ? null
                    : JacksonConfig.sharedJsonMapper().readTree(reqBytes);
            String method = reqNode != null && reqNode.has("method")
                    ? reqNode.get("method").asText()
                    : "";
            JsonNode idNode = reqNode == null ? null : reqNode.get("id");
            if ("tools/call".equals(method)) {
                String headerVal = exchange.getRequestHeaders().getFirst("X-Idempotency-Key");
                if (headerVal != null) {
                    capturedToolCallKeys.add(headerVal);
                }
            }
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            String respJson = buildJsonRpcResponse(method, idNode);
            byte[] body = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OkHttpClient okHttpClient = new OkHttpClient.Builder()
                    .sslSocketFactory(sslSocketFactory, trustManager)
                    .build();
            McpTransportClient client = new McpTransportClient(
                    Set.of(),
                    Map.of(),
                    okHttpClient,
                    Duration.ofSeconds(15),
                    2 * 1024 * 1024,
                    McpSessionPoolProperties.defaults(),
                    System::nanoTime,
                    serverSslContext,
                    null);
            try {
                StreamableHttpConfig cfg = new StreamableHttpConfig(
                        "https://localhost:" + port + "/mcp");
                JsonNode res = client.callTool(
                        "srv_idem_legacy",
                        cfg,
                        Map.of(),
                        "create_payment",
                        Map.of("amount", 100),
                        Duration.ofSeconds(5),
                        false,
                        "user_001",
                        "idem-key-streamable-001",
                        ExecutionControl.NONE);
                assertNotNull(res);
                assertEquals(List.of("idem-key-streamable-001"), capturedToolCallKeys);
            } finally {
                client.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void modernProtocolSupport_forwardsIdempotencyKeyHeader() throws Exception {
        List<String> capturedToolCallKeys = new CopyOnWriteArrayList<>();
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverSslContext));
        server.createContext("/mcp", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqNode = reqBytes.length == 0
                    ? null
                    : JacksonConfig.sharedJsonMapper().readTree(reqBytes);
            String method = reqNode != null && reqNode.has("method")
                    ? reqNode.get("method").asText()
                    : "";
            JsonNode idNode = reqNode == null ? null : reqNode.get("id");
            if ("tools/call".equals(method)) {
                String headerVal = exchange.getRequestHeaders().getFirst("X-Idempotency-Key");
                if (headerVal != null) {
                    capturedToolCallKeys.add(headerVal);
                }
            }
            String respJson = buildJsonRpcResponse(method, idNode);
            byte[] body = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            StreamableHttpConfig cfg = new StreamableHttpConfig(
                    "https://localhost:" + port + "/mcp");
            McpModernProtocolSupport.ModernBuiltClient built = McpModernProtocolSupport.buildClient(
                    cfg,
                    Map.of(),
                    Map.of(),
                    Duration.ofSeconds(5),
                    1024 * 1024,
                    serverSslContext,
                    null);
            try (McpIdentitySigner.ScopedOperator ignoredOp = McpIdentitySigner.bindOperator("user_002");
                    McpIdentitySigner.ScopedIdempotencyKey ignoredIdem =
                            McpIdentitySigner.bindIdempotencyKey("idem-key-modern-002")) {
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                JsonNode result = McpModernProtocolSupport.callTool(
                        built.client(), "create_payment", Map.of("amount", 200), deadline);
                assertNotNull(result);
                assertEquals(List.of("idem-key-modern-002"), capturedToolCallKeys);
            } finally {
                McpModernProtocolSupport.closeTransport(built.transport());
            }
        } finally {
            server.stop(0);
        }
    }

    private static String buildJsonRpcResponse(String method, JsonNode idNode) throws IOException {
        Object id = idNode == null || idNode.isNull()
                ? 1
                : (idNode.isNumber() ? idNode.numberValue() : idNode.asText());
        Map<String, Object> result;
        if ("initialize".equals(method)) {
            result = Map.of(
                    "protocolVersion", "2025-03-26",
                    "capabilities", Map.of("tools", Map.of()),
                    "serverInfo", Map.of("name", "idem-test-server", "version", "1.0.0"));
        } else if ("tools/list".equals(method)) {
            result = Map.of(
                    "tools", List.of(Map.of(
                            "name", "create_payment",
                            "description", "Create payment",
                            "inputSchema", Map.of(
                                    "type", "object",
                                    "properties", Map.of("amount", Map.of("type", "integer"))))));
        } else if ("tools/call".equals(method)) {
            result = Map.of(
                    "content", List.of(Map.of("type", "text", "text", "ok")),
                    "isError", false);
        } else {
            result = Map.of();
        }
        return JacksonConfig.sharedJsonMapper().writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", id,
                "result", result));
    }
}
