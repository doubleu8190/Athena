package com.athena.mcp.client;

import com.athena.common.execution.ExecutionControl;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import reactor.core.publisher.Mono;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import javax.net.ssl.SSLContext;

final class DefaultMcpClientConnector implements McpClientConnector {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final JacksonMcpJsonMapper MCP_JSON_MAPPER =
            new JacksonMcpJsonMapper(JSON_MAPPER);
    private static final Duration CLOSE_TIMEOUT = Duration.ofMillis(500);
    private static final Duration MAX_HTTP_CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final SSLContext customSslContext;
    private final String globalIdentitySigningSecret;
    private final int maxResponseBytes;

    DefaultMcpClientConnector(
            SSLContext customSslContext, String globalIdentitySigningSecret, int maxResponseBytes) {
        this.customSslContext = customSslContext;
        this.globalIdentitySigningSecret = globalIdentitySigningSecret;
        this.maxResponseBytes = maxResponseBytes;
    }

    int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    @Override
    public McpClientAdapter openClientWithProbe(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            long deadlineNanos,
            boolean discovery) {
        McpModernProtocolSupport.ModernBuiltClient modern =
                McpModernProtocolSupport.buildClient(
                        config,
                        secrets,
                        timeout,
                        maxResponseBytes,
                        customSslContext,
                        globalIdentitySigningSecret);
        try {
            io.modelcontextprotocol.modern.McpSchema.DiscoverResult discoverResult =
                    awaitWithinDeadline(modern.client().discover(), deadlineNanos, discovery);
            if (!McpModernProtocolSupport.supportsLatestVersion(discoverResult)) {
                McpModernProtocolSupport.closeTransport(modern.transport());
            } else {
                return new ModernClientAdapter(modern);
            }
        } catch (RuntimeException probeError) {
            McpModernProtocolSupport.closeTransport(modern.transport());
            if (!McpModernProtocolSupport.shouldFallbackToClassic(probeError)) {
                throw probeError;
            }
        }
        BuiltClient classic = buildClassicClient(config, secrets, timeout);
        // 池化管理会话失效与重建，禁用 SDK 在后台自动重初始化同一客户端
        classic.transport().setExceptionHandler(error -> {});
        try {
            awaitWithinDeadline(classic.client().initialize(), deadlineNanos, discovery);
            return new ClassicClientAdapter(classic);
        } catch (RuntimeException e) {
            closeClientResources(classic, true);
            throw e;
        }
    }

    @Override
    public String configFingerprint(McpServerConfig config, Map<String, String> secrets) {
        return computeConfigFingerprint(config, secrets);
    }

    static String computeConfigFingerprint(McpServerConfig config, Map<String, String> secrets) {
        if (config == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        digestField(digest, "transport", config.transport().name());
        digestConfig(digest, config);
        digestSecrets(digest, secrets != null ? secrets : Map.of());
        return HexFormat.of().formatHex(digest.digest());
    }

    private BuiltClient buildClassicClient(
            McpServerConfig config, Map<String, String> secrets, Duration timeout) {
        McpClientTransport transport = null;
        try {
            transport = createTransport(config, secrets, timeout);
            McpAsyncClient client =
                    McpClient.async(transport)
                            .requestTimeout(timeout)
                            .initializationTimeout(timeout)
                            .jsonSchemaValidator((schema, obj) ->
                                    io.modelcontextprotocol.json.schema.JsonSchemaValidator
                                            .ValidationResponse.asValid(null))
                            .build();
            return new BuiltClient(client, transport);
        } catch (RuntimeException e) {
            if (transport != null) {
                closeTransportOnly(transport);
            }
            throw e;
        }
    }

    private static void digestConfig(MessageDigest digest, McpServerConfig config) {
        if (config instanceof StreamableHttpConfig httpConfig) {
            digestField(digest, "url", httpConfig.url());
            return;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
    }

    private McpClientTransport createTransport(
            McpServerConfig config, Map<String, String> secrets, Duration timeout) {
        if (config instanceof StreamableHttpConfig httpConfig) {
            return createStreamableHttpTransport(httpConfig, secrets, timeout);
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
    }

    private McpClientTransport createStreamableHttpTransport(
            StreamableHttpConfig httpConfig, Map<String, String> secrets, Duration timeout) {
        URI uri = URI.create(httpConfig.url());
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        String endpoint =
                (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            endpoint = endpoint + "?" + uri.getRawQuery();
        }
        Duration connectTimeout =
                timeout.compareTo(MAX_HTTP_CONNECT_TIMEOUT) < 0
                        ? timeout
                        : MAX_HTTP_CONNECT_TIMEOUT;
        HttpClientStreamableHttpTransport.Builder builder =
                HttpClientStreamableHttpTransport.builder(origin)
                        .endpoint(endpoint)
                        .jsonMapper(MCP_JSON_MAPPER)
                        .openConnectionOnStartup(false)
                        .resumableStreams(false)
                        .maxResponseSize(maxResponseBytes)
                        .connectTimeout(connectTimeout)
                        .customizeClient(b -> {
                            // 强制禁用 HTTP/HTTPS 重定向，避免 3xx 跳转到内网/元数据端点绕过 SSRF 校验
                            b.followRedirects(HttpClient.Redirect.NEVER);
                            if (customSslContext != null) {
                                b.sslContext(customSslContext);
                            }
                        });
        String signingSecret =
                McpIdentitySigner.resolveSigningSecret(secrets, globalIdentitySigningSecret);
        builder.addHttpRequestCustomizer((req, method, endpointUri, body, ctx) -> {
            secrets.forEach((k, v) -> {
                if (!McpIdentitySigner.isInternalSecretHeader(k)) {
                    req.setHeader(k, v);
                }
            });
            applyClassicIdentityHeaders(req, method, endpointUri, signingSecret, ctx);
        });
        return builder.build();
    }

    private static void applyClassicIdentityHeaders(
            HttpRequest.Builder req,
            String method,
            URI endpointUri,
            @Nullable String signingSecret,
            @Nullable McpTransportContext ctx) {
        Object ctxOp = ctx != null ? ctx.get(McpIdentitySigner.REACTOR_CONTEXT_OPERATOR_KEY) : null;
        String opId =
                (ctxOp instanceof String s && !s.isBlank())
                        ? s.trim()
                        : McpIdentitySigner.currentOperatorId();
        if (opId != null && signingSecret != null) {
            String routePath = McpIdentitySigner.normalizeRoutePath(endpointUri);
            McpIdentitySigner.SignedHeaders signed =
                    McpIdentitySigner.sign(signingSecret, opId, method, routePath, Instant.now());
            req.setHeader(McpIdentitySigner.HEADER_OPERATOR_ID, signed.operatorId());
            req.setHeader(McpIdentitySigner.HEADER_TIMESTAMP, signed.timestamp());
            req.setHeader(McpIdentitySigner.HEADER_SIGNATURE, signed.signature());
        }
        Object ctxIdem =
                ctx != null ? ctx.get(McpIdentitySigner.REACTOR_CONTEXT_IDEMPOTENCY_KEY) : null;
        String idemKey =
                (ctxIdem instanceof String s && !s.isBlank())
                        ? s.trim()
                        : McpIdentitySigner.currentIdempotencyKey();
        if (idemKey != null && !idemKey.isBlank()) {
            req.setHeader(McpIdentitySigner.HEADER_IDEMPOTENCY_KEY, idemKey);
        }
    }

    static Duration remainingTimeout(long deadlineNanos, boolean discovery) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw McpTransportExceptionMapper.timeoutException(discovery);
        }
        return Duration.ofNanos(remainingNanos);
    }

    static <T> T awaitWithinDeadline(Mono<T> operation, long deadlineNanos, boolean discovery) {
        Duration remaining = remainingTimeout(deadlineNanos, discovery);
        ExecutionControl control =
                discovery ? ExecutionControl.NONE : McpAwaitSupport.currentControl();
        if (control != ExecutionControl.NONE) {
            return McpAwaitSupport.awaitWithControl(operation, remaining, control, discovery);
        }
        try {
            return operation.block(remaining);
        } catch (IllegalStateException e) {
            String msg = e.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("timeout")) {
                throw McpTransportExceptionMapper.timeoutException(discovery);
            }
            throw e;
        }
    }

    private static void closeClientResources(BuiltClient built, boolean graceful) {
        McpAsyncClient client = built.client();
        if (graceful) {
            try {
                client.closeGracefully().onErrorResume(e -> Mono.empty()).block(CLOSE_TIMEOUT);
            } catch (Exception ignored) {
                // 关闭超时或服务端已不可达时继续执行硬关闭
            }
        }
        try {
            client.close();
        } catch (Exception ignored) {
            // 传输可能已关闭，继续释放底层资源
        }
        closeJdkHttpClient(built.transport());
    }

    private static void closeTransportOnly(McpClientTransport transport) {
        try {
            transport.close();
        } catch (Exception ignored) {
            // 构建失败时尽力关闭已创建的传输
        }
        closeJdkHttpClient(transport);
    }

    private static void closeJdkHttpClient(McpClientTransport transport) {
        if (!(transport instanceof HttpClientStreamableHttpTransport)) {
            return;
        }
        try {
            Field field = HttpClientStreamableHttpTransport.class.getDeclaredField("httpClient");
            field.setAccessible(true);
            Object value = field.get(transport);
            if (value instanceof HttpClient httpClient) {
                httpClient.shutdownNow();
                httpClient.awaitTermination(Duration.ofMillis(200));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // SDK 内部字段不可用时仍保留传输层关闭结果
        }
    }

    private static void digestSecrets(MessageDigest digest, Map<String, String> secrets) {
        Map<String, String> sorted = new TreeMap<>(secrets);
        digestField(digest, "secrets-count", Integer.toString(sorted.size()));
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            digestField(digest, "secret-key", entry.getKey());
            digestField(digest, "secret-value", entry.getValue());
        }
    }

    private static void digestField(MessageDigest digest, String name, String value) {
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '=');
        if (value == null) {
            digest.update((byte) 0);
            return;
        }
        digest.update((byte) 1);
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    private static final class ClassicClientAdapter implements McpClientAdapter {
        private final BuiltClient built;

        ClassicClientAdapter(BuiltClient built) {
            this.built = built;
        }

        @Override
        public List<DiscoveredMcpTool> listTools(long deadlineNanos) {
            return McpToolConverter.collectClassicDiscoveredTools(built.client(), deadlineNanos);
        }

        @Override
        public JsonNode callTool(
                String remoteName, Map<String, Object> arguments, long deadlineNanos) {
            McpSchema.CallToolRequest request =
                    McpSchema.CallToolRequest.builder(remoteName).arguments(arguments).build();
            String operatorId = McpIdentitySigner.currentOperatorId();
            String idempotencyKey = McpIdentitySigner.currentIdempotencyKey();
            Mono<McpSchema.CallToolResult> callMono = built.client().callTool(request);
            Map<String, Object> transportCtx = new LinkedHashMap<>();
            if (operatorId != null && !operatorId.isBlank()) {
                transportCtx.put(McpIdentitySigner.REACTOR_CONTEXT_OPERATOR_KEY, operatorId);
            }
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                transportCtx.put(McpIdentitySigner.REACTOR_CONTEXT_IDEMPOTENCY_KEY, idempotencyKey);
            }
            if (!transportCtx.isEmpty()) {
                callMono =
                        callMono.contextWrite(ctx ->
                                ctx.put(
                                        McpTransportContext.KEY,
                                        McpTransportContext.create(transportCtx)));
            }
            McpSchema.CallToolResult result = awaitWithinDeadline(callMono, deadlineNanos, false);
            if (result == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_tool_protocol_failed");
            }
            return JSON_MAPPER.valueToTree(result);
        }

        @Override
        public Mono<Void> ping(long healthDeadlineNanos) {
            return built.client().ping().then();
        }

        @Override
        public void close(boolean graceful) {
            closeClientResources(built, graceful);
        }
    }

    private static final class ModernClientAdapter implements McpClientAdapter {
        private final McpModernProtocolSupport.ModernBuiltClient built;

        ModernClientAdapter(McpModernProtocolSupport.ModernBuiltClient built) {
            this.built = built;
        }

        @Override
        public List<DiscoveredMcpTool> listTools(long deadlineNanos) {
            return McpModernProtocolSupport.listTools(built.client(), deadlineNanos);
        }

        @Override
        public JsonNode callTool(
                String remoteName, Map<String, Object> arguments, long deadlineNanos) {
            return McpModernProtocolSupport.callTool(
                    built.client(), remoteName, arguments, deadlineNanos);
        }

        @Override
        public Mono<Void> ping(long healthDeadlineNanos) {
            return McpModernProtocolSupport.ping(built);
        }

        @Override
        public void close(boolean graceful) {
            McpModernProtocolSupport.closeTransport(built.transport());
        }
    }

    private record BuiltClient(McpAsyncClient client, McpClientTransport transport) {}
}
