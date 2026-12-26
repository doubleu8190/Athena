package com.athena.mcp.client;

import com.athena.common.execution.ExecutionControl;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import java.io.File;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.net.ssl.SSLContext;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;

final class DefaultMcpClientConnector implements McpClientConnector {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final JacksonMcpJsonMapper MCP_JSON_MAPPER = new JacksonMcpJsonMapper(JSON_MAPPER);
    private static final Duration CLOSE_TIMEOUT = Duration.ofMillis(500);

    private static final List<McpTransportFactory> FINGERPRINT_FACTORIES = List.of(
            new StreamableHttpFingerprintFactory(),
            new StdioFingerprintFactory());

    private final Set<String> allowedStdioBaseEnvNames;
    private final Map<String, String> stdioBaseEnvironment;
    private final SSLContext customSslContext;
    private final String globalIdentitySigningSecret;
    private final int maxResponseBytes;
    private final List<McpTransportFactory> transportFactories;

    DefaultMcpClientConnector(
            Set<String> allowedStdioBaseEnvNames,
            Map<String, String> hostEnvironment,
            SSLContext customSslContext,
            String globalIdentitySigningSecret,
            int maxResponseBytes) {
        this.allowedStdioBaseEnvNames = Set.copyOf(allowedStdioBaseEnvNames);
        this.stdioBaseEnvironment = filterBaseEnvironment(this.allowedStdioBaseEnvNames, hostEnvironment);
        this.customSslContext = customSslContext;
        this.globalIdentitySigningSecret = globalIdentitySigningSecret;
        this.maxResponseBytes = maxResponseBytes;
        this.transportFactories = List.of(
                new StreamableHttpTransportFactory(maxResponseBytes, customSslContext, globalIdentitySigningSecret),
                new StdioTransportFactory(this::buildStdioEnvironment));
    }

    int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    Set<String> getAllowedStdioBaseEnvNames() {
        return allowedStdioBaseEnvNames;
    }

    @Override
    public McpClientAdapter openClientWithProbe(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            long deadlineNanos,
            boolean discovery) {
        Map<String, String> stdioEnv = config instanceof StdioConfig
                ? buildStdioEnvironment(secrets)
                : Map.of();
        McpModernProtocolSupport.ModernBuiltClient modern = McpModernProtocolSupport.buildClient(
                config,
                secrets,
                stdioEnv,
                timeout,
                maxResponseBytes,
                customSslContext,
                globalIdentitySigningSecret);
        try {
            io.modelcontextprotocol.modern.McpSchema.DiscoverResult discoverResult = awaitWithinDeadline(
                    modern.client().discover(), deadlineNanos, discovery);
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
        classic.transport().setExceptionHandler(error -> {
        });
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
        McpTransportFactory factory = findFactory(FINGERPRINT_FACTORIES, config);
        factory.digestConfig(digest, config);
        digestSecrets(digest, secrets != null ? secrets : Map.of());
        return HexFormat.of().formatHex(digest.digest());
    }

    private BuiltClient buildClassicClient(
            McpServerConfig config, Map<String, String> secrets, Duration timeout) {
        McpClientTransport transport = null;
        try {
            McpTransportFactory factory = findFactory(transportFactories, config);
            transport = factory.create(config, secrets, timeout);
            McpAsyncClient client = McpClient.async(transport)
                    .requestTimeout(timeout)
                    .initializationTimeout(timeout)
                    .jsonSchemaValidator(
                            (schema, obj) -> io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse
                                    .asValid(null))
                    .build();
            return new BuiltClient(client, transport);
        } catch (RuntimeException e) {
            if (transport != null) {
                closeTransportOnly(transport);
            }
            throw e;
        }
    }

    private static McpTransportFactory findFactory(
            List<McpTransportFactory> factories, McpServerConfig config) {
        for (McpTransportFactory factory : factories) {
            if (factory.supports(config)) {
                return factory;
            }
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
    }

    static Set<String> parseAllowedEnvNames(String rawNames) {
        if (rawNames == null || rawNames.isBlank()) {
            return Set.of();
        }
        Set<String> names = new HashSet<>();
        for (String part : rawNames.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                names.add(trimmed);
            }
        }
        return Collections.unmodifiableSet(names);
    }

    static Map<String, String> filterBaseEnvironment(
            Set<String> allowedNames, Map<String, String> hostEnvironment) {
        if (allowedNames == null || allowedNames.isEmpty() || hostEnvironment == null) {
            return Map.of();
        }
        Map<String, String> filtered = new LinkedHashMap<>();
        for (String name : allowedNames) {
            if (name.toUpperCase(Locale.ROOT).startsWith("ATHENA_")) {
                continue;
            }
            String val = hostEnvironment.get(name);
            if (val != null && val.indexOf('\0') < 0) {
                filtered.put(name, val);
            }
        }
        return Collections.unmodifiableMap(filtered);
    }

    Map<String, String> buildStdioEnvironment(Map<String, String> serverCredentials) {
        Map<String, String> env = new LinkedHashMap<>(stdioBaseEnvironment);
        if (serverCredentials != null) {
            serverCredentials.forEach(
                    (k, v) -> {
                        if (k != null && !k.isBlank() && v != null) {
                            env.put(k, v);
                        }
                    });
        }
        return Collections.unmodifiableMap(env);
    }

    static Duration remainingTimeout(long deadlineNanos, boolean discovery) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw McpTransportExceptionMapper.timeoutException(discovery);
        }
        return Duration.ofNanos(remainingNanos);
    }

    static <T> T awaitWithinDeadline(
            Mono<T> operation, long deadlineNanos, boolean discovery) {
        Duration remaining = remainingTimeout(deadlineNanos, discovery);
        ExecutionControl control = discovery ? ExecutionControl.NONE : McpAwaitSupport.currentControl();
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

    private static void digestStdioConfig(MessageDigest digest, StdioConfig config) {
        digestField(digest, "command", config.command());
        digestField(digest, "args-count", Integer.toString(config.args().size()));
        for (String arg : config.args()) {
            digestField(digest, "arg", arg);
        }
        digestField(digest, "cwd", config.cwd());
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

    private static final class StreamableHttpFingerprintFactory implements McpTransportFactory {
        @Override
        public boolean supports(McpServerConfig config) {
            return config instanceof StreamableHttpConfig;
        }

        @Override
        public McpClientTransport create(McpServerConfig config, Map<String, String> secrets, Duration timeout) {
            throw new UnsupportedOperationException("fingerprint only");
        }

        @Override
        public void digestConfig(MessageDigest digest, McpServerConfig config) {
            digestField(digest, "url", ((StreamableHttpConfig) config).url());
        }
    }

    private static final class StdioFingerprintFactory implements McpTransportFactory {
        @Override
        public boolean supports(McpServerConfig config) {
            return config instanceof StdioConfig;
        }

        @Override
        public McpClientTransport create(McpServerConfig config, Map<String, String> secrets, Duration timeout) {
            throw new UnsupportedOperationException("fingerprint only");
        }

        @Override
        public void digestConfig(MessageDigest digest, McpServerConfig config) {
            digestStdioConfig(digest, (StdioConfig) config);
        }
    }

    private static final class StreamableHttpTransportFactory implements McpTransportFactory {
        private final int maxResponseBytes;
        private final SSLContext customSslContext;
        private final String globalIdentitySigningSecret;

        StreamableHttpTransportFactory(
                int maxResponseBytes, SSLContext customSslContext, String globalIdentitySigningSecret) {
            this.maxResponseBytes = maxResponseBytes;
            this.customSslContext = customSslContext;
            this.globalIdentitySigningSecret = globalIdentitySigningSecret;
        }

        @Override
        public boolean supports(McpServerConfig config) {
            return config instanceof StreamableHttpConfig;
        }

        @Override
        public McpClientTransport create(
                McpServerConfig config, Map<String, String> secrets, Duration timeout) {
            StreamableHttpConfig httpConfig = (StreamableHttpConfig) config;
            URI uri = URI.create(httpConfig.url());
            String origin = uri.getScheme() + "://" + uri.getRawAuthority();
            String endpoint = (uri.getRawPath() == null || uri.getRawPath().isEmpty())
                    ? "/"
                    : uri.getRawPath();
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                endpoint = endpoint + "?" + uri.getRawQuery();
            }
            Duration connectTimeout = timeout.compareTo(Duration.ofSeconds(10)) < 0
                    ? timeout
                    : Duration.ofSeconds(10);
            HttpClientStreamableHttpTransport.Builder builder = HttpClientStreamableHttpTransport.builder(origin)
                    .endpoint(endpoint)
                    .jsonMapper(MCP_JSON_MAPPER)
                    .openConnectionOnStartup(false)
                    .resumableStreams(false)
                    .maxResponseSize(maxResponseBytes)
                    .connectTimeout(connectTimeout)
                    .customizeClient(
                            b -> {
                                // 强制禁用 HTTP/HTTPS 重定向，避免 3xx 跳转到内网/元数据端点绕过 SSRF 校验
                                b.followRedirects(HttpClient.Redirect.NEVER);
                                if (customSslContext != null) {
                                    b.sslContext(customSslContext);
                                }
                            });
            String signingSecret = McpIdentitySigner.resolveSigningSecret(secrets, globalIdentitySigningSecret);
            builder.addHttpRequestCustomizer(
                    (req, method, endpointUri, body, ctx) -> {
                        secrets.forEach((k, v) -> {
                            if (!McpIdentitySigner.isInternalSecretHeader(k)) {
                                req.setHeader(k, v);
                            }
                        });
                        applyClassicIdentityHeaders(req, method, endpointUri, signingSecret, ctx);
                    });
            return builder.build();
        }

        @Override
        public void digestConfig(MessageDigest digest, McpServerConfig config) {
            digestField(digest, "url", ((StreamableHttpConfig) config).url());
        }

        private static void applyClassicIdentityHeaders(
                java.net.http.HttpRequest.Builder req,
                String method,
                URI endpointUri,
                String signingSecret,
                McpTransportContext ctx) {
            Object ctxOp = ctx != null ? ctx.get(McpIdentitySigner.REACTOR_CONTEXT_OPERATOR_KEY) : null;
            String opId = (ctxOp instanceof String s && !s.isBlank())
                    ? s.trim()
                    : McpIdentitySigner.currentOperatorId();
            if (opId != null && signingSecret != null) {
                String routePath = McpIdentitySigner.normalizeRoutePath(endpointUri);
                McpIdentitySigner.SignedHeaders signed = McpIdentitySigner.sign(
                        signingSecret, opId, method, routePath, java.time.Instant.now());
                req.setHeader(McpIdentitySigner.HEADER_OPERATOR_ID, signed.operatorId());
                req.setHeader(McpIdentitySigner.HEADER_TIMESTAMP, signed.timestamp());
                req.setHeader(McpIdentitySigner.HEADER_SIGNATURE, signed.signature());
            }
            Object ctxIdem = ctx != null ? ctx.get(McpIdentitySigner.REACTOR_CONTEXT_IDEMPOTENCY_KEY) : null;
            String idemKey = (ctxIdem instanceof String s && !s.isBlank())
                    ? s.trim()
                    : McpIdentitySigner.currentIdempotencyKey();
            if (idemKey != null && !idemKey.isBlank()) {
                req.setHeader(McpIdentitySigner.HEADER_IDEMPOTENCY_KEY, idemKey);
            }
        }
    }

    private static final class StdioTransportFactory implements McpTransportFactory {
        private final java.util.function.Function<Map<String, String>, Map<String, String>> envBuilder;

        StdioTransportFactory(
                java.util.function.Function<Map<String, String>, Map<String, String>> envBuilder) {
            this.envBuilder = envBuilder;
        }

        @Override
        public boolean supports(McpServerConfig config) {
            return config instanceof StdioConfig;
        }

        @Override
        public McpClientTransport create(
                McpServerConfig config, Map<String, String> secrets, Duration timeout) {
            StdioConfig stdioConfig = (StdioConfig) config;
            Map<String, String> stdioEnv = envBuilder.apply(secrets);
            ServerParameters params = ServerParameters.builder(stdioConfig.command())
                    .args(stdioConfig.args() != null ? stdioConfig.args() : List.of())
                    .env(stdioEnv)
                    .build();
            // ServerParameters 默认会注入 HOME/PATH/USER 等宿主环境变量，这里一并清空后仅保留白名单与密钥
            params.getEnv().clear();
            params.getEnv().putAll(stdioEnv);
            String cwd = stdioConfig.cwd();
            return new StdioClientTransport(params, MCP_JSON_MAPPER) {
                private final Object outboundSendLock = new Object();

                @Override
                public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
                    // StdioClientTransport 底层 outboundSink 为 unicast Sinks.Many，并发 tryEmitNext 会返回
                    // FAIL_NON_SERIALIZED
                    synchronized (outboundSendLock) {
                        return super.sendMessage(message);
                    }
                }

                @Override
                public List<String> protocolVersions() {
                    return List.of(
                            ProtocolVersions.MCP_2024_11_05,
                            ProtocolVersions.MCP_2025_03_26,
                            ProtocolVersions.MCP_2025_06_18,
                            ProtocolVersions.MCP_2025_11_25);
                }

                @Override
                protected ProcessBuilder getProcessBuilder() {
                    ProcessBuilder pb = super.getProcessBuilder();
                    pb.environment().clear();
                    pb.environment().putAll(stdioEnv);
                    if (cwd != null && !cwd.isBlank()) {
                        pb.directory(new File(cwd));
                    }
                    return pb;
                }
            };
        }

        @Override
        public void digestConfig(MessageDigest digest, McpServerConfig config) {
            digestStdioConfig(digest, (StdioConfig) config);
        }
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
        public JsonNode callTool(String remoteName, Map<String, Object> arguments, long deadlineNanos) {
            McpSchema.CallToolRequest request = McpSchema.CallToolRequest.builder(remoteName)
                    .arguments(arguments)
                    .build();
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
                callMono = callMono.contextWrite(
                        ctx -> ctx.put(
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
        public JsonNode callTool(String remoteName, Map<String, Object> arguments, long deadlineNanos) {
            return McpModernProtocolSupport.callTool(built.client(), remoteName, arguments, deadlineNanos);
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

    private record BuiltClient(McpAsyncClient client, McpClientTransport transport) {
    }
}
