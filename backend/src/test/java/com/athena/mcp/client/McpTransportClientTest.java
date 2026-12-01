package com.athena.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class McpTransportClientTest {

    private static SSLSocketFactory sslSocketFactory;
    private static X509TrustManager trustManager;

    private MockWebServer server;
    private OkHttpClient okHttpClient;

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
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            sslSocketFactory = sslContext.getSocketFactory();
        } finally {
            Files.deleteIfExists(ksPath);
            Files.deleteIfExists(tempDir);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.useHttps(sslSocketFactory, false);
        server.start();
        okHttpClient =
                new OkHttpClient.Builder().sslSocketFactory(sslSocketFactory, trustManager).build();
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

    private McpTransportClient newClient(Duration deadline, int maxResponseBytes) {
        return new McpTransportClient(
                Set.of("PATH"),
                Map.of("PATH", "/usr/bin", "ATHENA_MCP_SECRET_KEY", "leak"),
                okHttpClient,
                deadline,
                maxResponseBytes);
    }

    @Test
    void httpDiscoverParsesJsonAndSseResponsesAndEnforcesRedirectAndAuthGuards() throws Exception {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .addHeader("Mcp-Session-Id", "mcp-sess-1")
                        .setBody(
                                "event: message\n"
                                        + "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"capabilities\":{\"tools\":{}}}}\n\n"));

        server.enqueue(new MockResponse().setResponseCode(202));

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                                """
                                {
                                  "jsonrpc": "2.0",
                                  "id": 2,
                                  "result": {
                                    "tools": [
                                      {
                                        "name": "query_crm",
                                        "description": "查询客户\\u0007信息",
                                        "inputSchema": {"type": "object", "properties": {"id": {"type": "string"}}}
                                      }
                                    ]
                                  }
                                }
                                """));

        McpTransportClient client =
                newClient(Duration.ofSeconds(10), McpTransportClient.DEFAULT_MAX_RESPONSE_BYTES);
        String rpcUrl = server.url("/rpc").toString();

        List<DiscoveredMcpTool> tools =
                client.discover(
                        new StreamableHttpConfig(rpcUrl), Map.of("Authorization", "Bearer sec"));
        assertEquals(1, tools.size());
        assertEquals("query_crm", tools.get(0).remoteName());
        assertEquals("查询客户信息", tools.get(0).description());

        RecordedRequest initReq = server.takeRequest();
        RecordedRequest notifyReq = server.takeRequest();
        RecordedRequest listReq = server.takeRequest();
        assertEquals("Bearer sec", initReq.getHeader("Authorization"));
        assertEquals("mcp-sess-1", notifyReq.getHeader("Mcp-Session-Id"));
        assertEquals("mcp-sess-1", listReq.getHeader("Mcp-Session-Id"));

        // 验证 3xx 重定向被直接拒绝且不跟随
        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", "https://169.254.169.254/latest"));
        DomainException redirectEx =
                assertThrows(
                        DomainException.class,
                        () -> client.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_redirect_rejected", redirectEx.getCode());
        assertEquals(4, server.getRequestCount());

        // 验证 401/403 被拦截
        server.enqueue(new MockResponse().setResponseCode(403));
        DomainException deniedEx =
                assertThrows(
                        DomainException.class,
                        () -> client.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_access_denied", deniedEx.getCode());
    }

    @Test
    void sseLongLivedStreamReturnsImmediatelyOnFirstJsonRpcWithoutWaitingForEof() {
        String rawEvent =
                "event: message\n"
                        + "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"capabilities\":{\"tools\":{}}}}\n\n";
        int rawBytes = rawEvent.getBytes(StandardCharsets.UTF_8).length;
        String padComment = ":" + " ".repeat(Math.max(1, 256 - rawBytes - 2)) + "\n";
        String firstEvent = padComment + rawEvent;
        String trailingKeepalive = ": keepalive\n\n";
        int firstEventBytes = firstEvent.getBytes(StandardCharsets.UTF_8).length;

        // 首事件 >= 256B 确保请求体无节流阻塞，发送首事件后停顿 3.2s 才发送心跳注释，若等待 EOF 将触发 2s 超时
        // （同时保持 < MockWebServer.shutdown() 的 5s 等待上限，保证夹具优雅退出）
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(firstEvent + trailingKeepalive)
                        .throttleBody(firstEventBytes, 3200, TimeUnit.MILLISECONDS));
        server.enqueue(new MockResponse().setResponseCode(202));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                                """
                                {
                                  "jsonrpc": "2.0",
                                  "id": 2,
                                  "result": {
                                    "tools": [
                                      {
                                        "name": "ping",
                                        "description": "健康检查",
                                        "inputSchema": {"type": "object"}
                                      }
                                    ]
                                  }
                                }
                                """));

        McpTransportClient client =
                newClient(Duration.ofSeconds(2), McpTransportClient.DEFAULT_MAX_RESPONSE_BYTES);
        long startNanos = System.nanoTime();
        List<DiscoveredMcpTool> tools =
                client.discover(new StreamableHttpConfig(server.url("/rpc").toString()), Map.of());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(1, tools.size());
        assertEquals("ping", tools.get(0).remoteName());
        assertTrue(elapsedMs < 2000L, "SSE 应在收到首个 JSON-RPC 后立即返回而非等待 EOF, elapsedMs=" + elapsedMs);
    }

    @Test
    void rejectsOversizedJsonAndSseResponsesExceedingMaxResponseBytes() {
        McpTransportClient tightClient = newClient(Duration.ofSeconds(5), 128);
        String rpcUrl = server.url("/rpc").toString();

        // 1. 普通 JSON 响应超限
        String bigJson = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"pad\":\"" + "x".repeat(200) + "\"}}";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(bigJson));
        DomainException jsonEx =
                assertThrows(
                        DomainException.class,
                        () -> tightClient.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_discovery_result_invalid", jsonEx.getCode());

        // 2. SSE 流响应超限（含超长单行）
        String bigSse =
                "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"pad\":\""
                        + "y".repeat(200)
                        + "\"}}\n\n";
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody(bigSse));
        DomainException sseEx =
                assertThrows(
                        DomainException.class,
                        () -> tightClient.discover(new StreamableHttpConfig(rpcUrl), Map.of()));
        assertEquals("mcp_discovery_result_invalid", sseEx.getCode());
    }

    @Test
    void stdioEnvironmentWhitelistBlocksAthenaSecretsAndPreservesServerCredentials() {
        McpTransportClient client =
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
                        1024 * 1024);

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
        // 使用 /bin/sh 模拟一个最小 JSON-RPC 2.0 MCP Server
        String script =
                "while IFS= read -r line; do "
                        + "case \"$line\" in "
                        + "*\\\"initialize\\\"*) echo '{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"capabilities\":{\"tools\":{}}}}' ;; "
                        + "*\\\"tools/list\\\"*) echo '{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"echo_env\",\"description\":\"回显\",\"inputSchema\":{\"type\":\"object\"}}]}}' ;; "
                        + "*\\\"tools/call\\\"*) echo '{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok:'\"$MY_SECRET\"'\"}]}}' ;; "
                        + "esac; "
                        + "done";

        McpTransportClient client =
                new McpTransportClient(
                        Set.of("PATH"),
                        Map.of("PATH", "/bin:/usr/bin", "ATHENA_SECRET", "forbidden"),
                        okHttpClient,
                        Duration.ofSeconds(5),
                        1024 * 1024);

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
}
