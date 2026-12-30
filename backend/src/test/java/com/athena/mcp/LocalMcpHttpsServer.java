package com.athena.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import okhttp3.OkHttpClient;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** 基于 JDK 内置 HttpsServer 的真实本地 HTTPS MCP 测试服务（零 Mock / 零 MockWebServer）。 */
public final class LocalMcpHttpsServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TlsMaterial TLS = initTlsMaterial();

    private final HttpsServer server;
    private final AtomicReference<String> toolsJsonRef;
    private final String url;

    public LocalMcpHttpsServer(String initialToolsJsonArray) {
        this.toolsJsonRef = new AtomicReference<>(initialToolsJsonArray);
        try {
            this.server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to bind local HTTPS MCP server", e);
        }
        this.server.setHttpsConfigurator(new HttpsConfigurator(TLS.sslContext()));
        this.server.createContext("/mcp", this::handle);
        this.server.start();
        this.url = "https://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    public String url() {
        return url;
    }

    public void setToolsJson(String toolsJsonArray) {
        toolsJsonRef.set(toolsJsonArray);
    }

    public static OkHttpClient newTrustedOkHttpClient() {
        return new OkHttpClient.Builder()
                .sslSocketFactory(TLS.sslContext().getSocketFactory(), TLS.trustManager())
                .build();
    }

    public static SSLContext sslContext() {
        return TLS.sslContext();
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
        if (bodyBytes.length == 0) {
            send(exchange, 202, "");
            return;
        }
        JsonNode req = MAPPER.readTree(bodyBytes);
        String method = req.path("method").asText("");
        String idJson = req.has("id") ? MAPPER.writeValueAsString(req.get("id")) : "null";
        if ("server/discover".equals(method)) {
            send(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":"
                            + idJson
                            + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
            return;
        }
        if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "it-session-1");
            send(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":"
                            + idJson
                            + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                            + "\"capabilities\":{\"tools\":{}},"
                            + "\"serverInfo\":{\"name\":\"athena-it\",\"version\":\"1.0\"}}}");
            return;
        }
        if (method.startsWith("notifications/")) {
            send(exchange, 202, "");
            return;
        }
        if ("tools/list".equals(method)) {
            send(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":"
                            + idJson
                            + ",\"result\":{\"tools\":"
                            + toolsJsonRef.get()
                            + "}}");
            return;
        }
        if ("ping".equals(method)) {
            send(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{}}");
            return;
        }
        send(
                exchange,
                200,
                "{\"jsonrpc\":\"2.0\",\"id\":"
                        + idJson
                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
    }

    private static void send(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (!json.isEmpty()) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
        }
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private record TlsMaterial(SSLContext sslContext, X509TrustManager trustManager) {}

    private static TlsMaterial initTlsMaterial() {
        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("athena-mcp-it-tls-");
            Path ksPath = tempDir.resolve("server.p12");
            Process proc =
                    new ProcessBuilder(
                                    "keytool",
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
            X509TrustManager trustManager = null;
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    trustManager = x509;
                    break;
                }
            }
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            return new TlsMaterial(ctx, trustManager);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize test TLS material", e);
        } finally {
            if (tempDir != null) {
                try {
                    Files.deleteIfExists(tempDir.resolve("server.p12"));
                    Files.deleteIfExists(tempDir);
                } catch (IOException ignored) {
                    // 测试临时文件清理失败不影响测试执行
                }
            }
        }
    }
}
