package com.athena.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.execution.ExecutionControl;
import com.athena.web.DomainException;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class McpIdentitySignerIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void sign_matchesCanonicalFormatAndHidesInternalSecretHeader() {
        McpIdentitySigner.SignedHeaders signed = McpIdentitySigner.sign(
                "unit-secret", "P9001", "POST", "/mcp/payroll_audit/", Instant.ofEpochSecond(1700000000));
        assertThat(signed.operatorId()).isEqualTo("P9001");
        assertThat(signed.timestamp()).isEqualTo("1700000000");
        assertThat(signed.signature()).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(McpIdentitySigner.isInternalSecretHeader("x-athena-signing-secret")).isTrue();
        assertThat(McpIdentitySigner.isInternalSecretHeader("Authorization")).isFalse();
        assertThat(McpIdentitySigner.normalizeRoutePath(URI.create("https://127.0.0.1:8443/mcp/payroll_audit/")))
                .isEqualTo("/mcp/payroll_audit");
    }

    @Test
    void callTool_overHttpsWithCustomCaAndHmacSigning_verifiesSignatureEndToEnd() throws Exception {
        Path caKey = tempDir.resolve("ca.key");
        Path caCert = tempDir.resolve("ca.crt");
        Path serverKey = tempDir.resolve("server.key");
        Path serverCsr = tempDir.resolve("server.csr");
        Path serverExt = tempDir.resolve("server.ext");
        Path serverCert = tempDir.resolve("server.crt");
        Path dbFile = tempDir.resolve("payroll.db");

        Files.writeString(
                serverExt,
                "basicConstraints=CA:FALSE\n"
                        + "keyUsage=digitalSignature,keyEncipherment\n"
                        + "extendedKeyUsage=serverAuth\n"
                        + "subjectAltName=IP:127.0.0.1,DNS:localhost\n");

        runCommand("openssl", "genrsa", "-out", caKey.toString(), "2048");
        runCommand(
                "openssl", "req", "-x509", "-new", "-nodes", "-key", caKey.toString(),
                "-sha256", "-days", "30", "-subj", "/CN=Athena-Test-CA", "-out", caCert.toString());
        runCommand("openssl", "genrsa", "-out", serverKey.toString(), "2048");
        runCommand(
                "openssl", "req", "-new", "-key", serverKey.toString(),
                "-subj", "/CN=127.0.0.1", "-out", serverCsr.toString());
        runCommand(
                "openssl", "x509", "-req", "-in", serverCsr.toString(),
                "-CA", caCert.toString(), "-CAkey", caKey.toString(), "-CAcreateserial",
                "-out", serverCert.toString(), "-days", "30", "-sha256",
                "-extfile", serverExt.toString());

        int port = findFreePort();
        String signingSecret = "integration-test-hmac-secret";
        Path repoRoot = resolveRepoRoot();
        Path serverLog = tempDir.resolve("payroll-server.log");

        Process process = new ProcessBuilder(
                        "python3",
                        "-m",
                        "mcp_servers.enterprise_payroll.mcp_server",
                        "--transport",
                        "streamable-http",
                        "--profile",
                        "payroll_audit",
                        "--host",
                        "127.0.0.1",
                        "--port",
                        Integer.toString(port),
                        "--path",
                        "/mcp/payroll_audit",
                        "--state-file",
                        dbFile.toString(),
                        "--identity-signing-secret",
                        signingSecret,
                        "--tls-cert",
                        serverCert.toString(),
                        "--tls-key",
                        serverKey.toString())
                .directory(repoRoot.toFile())
                .redirectErrorStream(true)
                .redirectOutput(serverLog.toFile())
                .start();

        McpProperties mcpProperties = new McpProperties(
                null, 1, null, 15, 2 * 1024 * 1024, caCert.toString());
        SecurityProperties securityProperties = new SecurityProperties(
                SecurityProperties.defaultIdentityBoundParams(),
                SecurityProperties.defaults().identitySpoofingPolicy(),
                signingSecret);
        McpTransportClient client = new McpTransportClient(
                mcpProperties,
                new OkHttpClient(),
                McpSessionPoolProperties.defaults(),
                securityProperties);
        StreamableHttpConfig config = new StreamableHttpConfig(
                "https://127.0.0.1:" + port + "/mcp/payroll_audit");

        try {
            waitForTcpPort(port, Duration.ofSeconds(10));

            // 1. 合法 HMAC 签名调用成功
            JsonNode okRes;
            try {
                okRes = client.callTool(
                        "srv_payroll_ok",
                        config,
                        Map.of(McpIdentitySigner.SECRET_KEY_SIGNING_SECRET, signingSecret),
                        "pay_list_variance_alerts",
                        Map.of("run_id", "RUN-2026-12-HQ", "severity", "HIGH"),
                        Duration.ofSeconds(10),
                        false,
                        "P9001",
                        null,
                        ExecutionControl.NONE);
            } catch (Exception e) {
                String logText = Files.exists(serverLog) ? Files.readString(serverLog) : "";
                throw new AssertionError("Server output:\n" + logText, e);
            }
            assertThat(okRes.path("isError").asBoolean(false)).isFalse();
            assertThat(okRes.path("structuredContent").path("total").asInt()).isEqualTo(6);

            // 2. 伪造 operator_id 与签名身份不一致时返回 OPERATOR_MISMATCH
            JsonNode mismatchRes = client.callTool(
                    "srv_payroll_mismatch",
                    config,
                    Map.of(),
                    "pay_list_runs_and_scopes",
                    Map.of("operator_id", "P9002"),
                    Duration.ofSeconds(10),
                    false,
                    "P9001",
                    null,
                    ExecutionControl.NONE);
            assertThat(mismatchRes.path("isError").asBoolean(false)).isTrue();
            assertThat(mismatchRes.path("content").toString()).contains("OPERATOR_MISMATCH");

            // 3. 错误签名密钥被服务端 401 拒绝
            assertThatThrownBy(() -> client.callTool(
                    "srv_payroll_bad_secret",
                    config,
                    Map.of(McpIdentitySigner.SECRET_KEY_SIGNING_SECRET, "wrong-secret"),
                    "pay_list_runs_and_scopes",
                    Map.of(),
                    Duration.ofSeconds(10),
                    false,
                    "P9001",
                    null,
                    ExecutionControl.NONE))
                    .isInstanceOf(DomainException.class);
        } finally {
            client.close();
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
    }

    private static Path resolveRepoRoot() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("mcp_servers"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("Cannot locate repository root containing mcp_servers/");
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void waitForTcpPort(int port, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
                return;
            } catch (IOException ignored) {
                Thread.sleep(100);
            }
        }
        throw new AssertionError("Python HTTPS MCP server did not start on port " + port);
    }

    private static void runCommand(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        if (!p.waitFor(15, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new AssertionError("Command failed: " + List.of(cmd) + "\n" + output);
        }
    }
}
