package com.athena.mcp.client;

import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.McpProperties;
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
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import io.modelcontextprotocol.modern.client.transport.McpHttpStatusException;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import io.modelcontextprotocol.spec.ProtocolVersions;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import jakarta.annotation.PreDestroy;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 受控 MCP 客户端适配器（基于官方
 * io.modelcontextprotocol.sdk:mcp-core），保留环境变量白名单、禁止重定向、响应大小与超时门禁。
 */
@Component
public class McpTransportClient {

    public static final int MAX_DISCOVERY_PAGES = 100;
    public static final int MAX_DISCOVERED_TOOLS = 200;

    private static final Logger log = LoggerFactory.getLogger(McpTransportClient.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final JacksonMcpJsonMapper MCP_JSON_MAPPER = new JacksonMcpJsonMapper(JSON_MAPPER);
    private static final Duration POOL_REQUEST_TIMEOUT = Duration.ofHours(24);
    private static final Duration HEALTH_CHECK_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration CLOSE_TIMEOUT = Duration.ofMillis(500);

    private final Set<String> allowedStdioBaseEnvNames;
    private final Map<String, String> stdioBaseEnvironment;
    private final SSLContext customSslContext;
    private final String globalIdentitySigningSecret;
    private final Duration deadline;
    // 仅作用于 Streamable HTTP 响应体上限；Stdio 子进程传输不适用该限制
    private final int maxResponseBytes;
    private final McpSessionPoolProperties poolProperties;
    private final LongSupplier ticker;
    private final long idleTimeoutNanos;
    private final long ttlNanos;
    private final long healthCheckIntervalNanos;
    private static final class SessionHandle extends McpSessionHandle<ClientAdapter> {
        SessionHandle(long nowNanos) {
            super(nowNanos);
        }
    }
    private final ConcurrentHashMap<SessionKey, SessionHandle> sessions = new ConcurrentHashMap<>();
    private final AtomicLong closedSessionCounter = new AtomicLong();
    private final ScheduledExecutorService evictionExecutor;
    private volatile boolean closed;

    @Autowired
    public McpTransportClient(
            McpProperties mcpProperties,
            OkHttpClient okHttpClient,
            McpSessionPoolProperties poolProperties,
            com.athena.config.properties.SecurityProperties securityProperties) {
        this(
                parseAllowedEnvNames(
                        mcpProperties != null ? mcpProperties.stdioBaseEnvNames() : null),
                System.getenv(),
                okHttpClient,
                resolveDeadline(mcpProperties),
                resolveMaxResponseBytes(mcpProperties),
                poolProperties != null ? poolProperties : McpSessionPoolProperties.defaults(),
                System::nanoTime,
                resolveCustomSslContext(okHttpClient, mcpProperties),
                securityProperties != null ? securityProperties.mcpIdentitySigningSecret() : null);
    }

    public McpTransportClient(
            McpProperties mcpProperties,
            OkHttpClient okHttpClient,
            McpSessionPoolProperties poolProperties) {
        this(
                mcpProperties,
                okHttpClient,
                poolProperties,
                com.athena.config.properties.SecurityProperties.defaults());
    }

    public McpTransportClient(McpProperties mcpProperties, OkHttpClient okHttpClient) {
        this(mcpProperties, okHttpClient, McpSessionPoolProperties.defaults());
    }

    McpTransportClient(
            Set<String> allowedStdioBaseEnvNames,
            Map<String, String> hostEnvironment,
            OkHttpClient okHttpClient,
            Duration deadline,
            int maxResponseBytes) {
        this(
                allowedStdioBaseEnvNames,
                hostEnvironment,
                okHttpClient,
                deadline,
                maxResponseBytes,
                McpSessionPoolProperties.defaults(),
                System::nanoTime,
                extractSslContext(okHttpClient),
                null);
    }

    McpTransportClient(
            Set<String> allowedStdioBaseEnvNames,
            Map<String, String> hostEnvironment,
            OkHttpClient okHttpClient,
            Duration deadline,
            int maxResponseBytes,
            McpSessionPoolProperties poolProperties,
            LongSupplier ticker) {
        this(
                allowedStdioBaseEnvNames,
                hostEnvironment,
                okHttpClient,
                deadline,
                maxResponseBytes,
                poolProperties,
                ticker,
                extractSslContext(okHttpClient),
                null);
    }

    McpTransportClient(
            Set<String> allowedStdioBaseEnvNames,
            Map<String, String> hostEnvironment,
            OkHttpClient okHttpClient,
            Duration deadline,
            int maxResponseBytes,
            McpSessionPoolProperties poolProperties,
            LongSupplier ticker,
            SSLContext customSslContext,
            String globalIdentitySigningSecret) {
        this.allowedStdioBaseEnvNames = Set.copyOf(allowedStdioBaseEnvNames);
        this.stdioBaseEnvironment = filterBaseEnvironment(this.allowedStdioBaseEnvNames, hostEnvironment);
        this.customSslContext = customSslContext;
        this.globalIdentitySigningSecret =
                (globalIdentitySigningSecret != null && !globalIdentitySigningSecret.isBlank())
                        ? globalIdentitySigningSecret.trim()
                        : null;
        this.deadline = Objects.requireNonNull(deadline, "deadline must not be null");
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive");
        }
        this.maxResponseBytes = maxResponseBytes;
        this.poolProperties = Objects.requireNonNull(poolProperties, "poolProperties must not be null");
        this.ticker = Objects.requireNonNull(ticker, "ticker must not be null");
        this.idleTimeoutNanos = Duration.ofSeconds(poolProperties.idleTimeoutSeconds()).toNanos();
        this.ttlNanos = Duration.ofSeconds(poolProperties.ttlSeconds()).toNanos();
        this.healthCheckIntervalNanos = Duration.ofSeconds(poolProperties.healthCheckIntervalSeconds()).toNanos();
        if (poolProperties.enabled()
                && (poolProperties.idleTimeoutSeconds() > 0 || poolProperties.ttlSeconds() > 0)) {
            long evictionIntervalSeconds = resolveEvictionIntervalSeconds(poolProperties);
            this.evictionExecutor = Executors.newSingleThreadScheduledExecutor(
                    runnable -> {
                        Thread thread = new Thread(runnable, "mcp-session-pool-evictor");
                        thread.setDaemon(true);
                        return thread;
                    });
            this.evictionExecutor.scheduleAtFixedRate(
                    () -> {
                        try {
                            evictExpiredSessions();
                        } catch (Exception ignored) {
                            // 后台驱逐异常不影响定时任务继续运行
                        }
                    },
                    evictionIntervalSeconds,
                    evictionIntervalSeconds,
                    TimeUnit.SECONDS);
        } else {
            this.evictionExecutor = null;
        }
    }

    private static long resolveEvictionIntervalSeconds(McpSessionPoolProperties props) {
        long candidate = Long.MAX_VALUE;
        if (props.idleTimeoutSeconds() > 0) {
            candidate = Math.min(candidate, props.idleTimeoutSeconds());
        }
        if (props.healthCheckIntervalSeconds() > 0) {
            candidate = Math.min(candidate, props.healthCheckIntervalSeconds());
        }
        if (candidate == Long.MAX_VALUE) {
            candidate = 30L;
        }
        return Math.max(30L, candidate);
    }

    public Duration getDeadline() {
        return deadline;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public Set<String> getAllowedStdioBaseEnvNames() {
        return allowedStdioBaseEnvNames;
    }

    private static Duration resolveDeadline(McpProperties properties) {
        int seconds = properties != null ? properties.deadlineSeconds() : McpProperties.defaults().deadlineSeconds();
        if (seconds <= 0) {
            throw new IllegalArgumentException("mcp.deadlineSeconds must be positive");
        }
        return Duration.ofSeconds(seconds);
    }

    private static int resolveMaxResponseBytes(McpProperties properties) {
        int maxBytes = properties != null ? properties.maxResponseBytes()
                : McpProperties.defaults().maxResponseBytes();
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("mcp.maxResponseBytes must be positive");
        }
        return maxBytes;
    }

    private static SSLContext resolveCustomSslContext(OkHttpClient okHttpClient, McpProperties mcpProperties) {
        String caPath = mcpProperties != null ? mcpProperties.tlsCaCertPath() : null;
        if (caPath != null && !caPath.isBlank()) {
            SSLContext fromCa = McpTlsSupport.loadSslContextWithExtraCa(caPath.trim());
            if (fromCa != null) {
                return fromCa;
            }
        }
        return extractSslContext(okHttpClient);
    }

    private static SSLContext extractSslContext(OkHttpClient okHttpClient) {
        if (okHttpClient == null || okHttpClient.x509TrustManager() == null) {
            return null;
        }
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(
                    null, new TrustManager[] { okHttpClient.x509TrustManager() }, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            return null;
        }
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

    /**
     * 严格按白名单提取宿主环境变量，绝不透传任何未授权变量（如 ATHENA_* 密钥）。
     */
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

    /**
     * 在单一 deadline 内连接远端 MCP Server 并发现全部工具定义。
     */
    public List<DiscoveredMcpTool> discover(McpServerConfig config, Map<String, String> secrets) {
        return discover(null, config, secrets);
    }

    public List<DiscoveredMcpTool> discover(
            String serverId, McpServerConfig config, Map<String, String> secrets) {
        return withPooledClient(
                serverId,
                config,
                secrets,
                deadline,
                true,
                true,
                McpTransportClient::collectDiscoveredTools);
    }

    private static List<DiscoveredMcpTool> collectDiscoveredTools(
            ClientAdapter client, long deadlineNanos) {
        return client.listTools(deadlineNanos);
    }

    private static List<DiscoveredMcpTool> collectClassicDiscoveredTools(
            McpAsyncClient client, long deadlineNanos) {
        List<DiscoveredMcpTool> collector = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
            Mono<McpSchema.ListToolsResult> pageCall = cursor == null ? client.listTools() : client.listTools(cursor);
            McpSchema.ListToolsResult pageResult = awaitWithinDeadline(pageCall, deadlineNanos, true);
            if (pageResult == null || pageResult.tools() == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
            if (collector.size() + pageResult.tools().size() > MAX_DISCOVERED_TOOLS) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_limit");
            }
            for (McpSchema.Tool tool : pageResult.tools()) {
                collector.add(convertTool(tool));
            }
            cursor = pageResult.nextCursor();
            if (cursor == null || cursor.isEmpty()) {
                return List.copyOf(collector);
            }
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_page_limit");
    }

    /**
     * 调用远端 MCP 工具并返回 JSON-RPC result 对象（默认不重试非幂等操作）。
     */
    public JsonNode callTool(
            McpServerConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout) {
        return callTool(null, config, secrets, remoteName, arguments, timeout, false);
    }

    public JsonNode callTool(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout) {
        return callTool(serverId, config, secrets, remoteName, arguments, timeout, false);
    }

    public JsonNode callTool(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout,
            boolean allowOperationRetry) {
        return callTool(serverId, config, secrets, remoteName, arguments, timeout, allowOperationRetry, null);
    }

    public JsonNode callTool(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout,
            boolean allowOperationRetry,
            String operatorId) {
        return callTool(
                serverId,
                config,
                secrets,
                remoteName,
                arguments,
                timeout,
                allowOperationRetry,
                operatorId,
                ExecutionControl.NONE);
    }

    public JsonNode callTool(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout,
            boolean allowOperationRetry,
            String operatorId,
            ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        if (effectiveControl.isCancelled()) {
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "mcp_tool_cancelled");
        }
        Duration effectiveTimeout = timeout != null ? timeout : deadline;
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        try (AutoCloseable controlScope = McpAwaitSupport.bindScope(effectiveControl);
                McpIdentitySigner.ScopedOperator ignored = McpIdentitySigner.bindOperator(operatorId)) {
            return withPooledClient(
                    serverId,
                    config,
                    secrets,
                    effectiveTimeout,
                    false,
                    allowOperationRetry,
                    (client, deadlineNanos) -> client.callTool(remoteName, safeArgs, deadlineNanos));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("MCP call scope close failed", e);
        }
    }

    @FunctionalInterface
    private interface ClientOperation<T> {
        T execute(ClientAdapter client, long deadlineNanos);
    }

    private <T> T withEphemeralClient(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            boolean discovery,
            ClientOperation<T> operation) {
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        ClientAdapter adapter = null;
        try {
            adapter = openClientWithProbe(config, safeSecrets, timeout, deadlineNanos, discovery);
            return operation.execute(adapter, deadlineNanos);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw mapTransportException(e, discovery);
        } finally {
            if (adapter != null) {
                adapter.close(true);
            }
        }
    }

    private static Duration remainingTimeout(long deadlineNanos, boolean discovery) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw timeoutException(discovery);
        }
        return Duration.ofNanos(remainingNanos);
    }

    private static <T> T awaitWithinDeadline(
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
                throw timeoutException(discovery);
            }
            throw e;
        }
    }

    private ClientAdapter openClientWithProbe(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            long deadlineNanos,
            boolean discovery) {
        Map<String, String> stdioEnv = config instanceof StdioConfig ? buildStdioEnvironment(secrets) : Map.of();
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
        BuiltClient classic = buildClient(config, secrets, timeout);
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

    private BuiltClient buildClient(
            McpServerConfig config, Map<String, String> secrets, Duration timeout) {
        McpClientTransport transport = null;
        try {
            if (config instanceof StreamableHttpConfig httpConfig) {
                transport = buildStreamableHttpTransport(httpConfig, secrets, timeout);
            } else if (config instanceof StdioConfig stdioConfig) {
                transport = buildStdioTransport(stdioConfig, secrets);
            } else {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
            }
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

    private McpClientTransport buildStreamableHttpTransport(
            StreamableHttpConfig httpConfig, Map<String, String> secrets, Duration timeout) {
        URI uri = URI.create(httpConfig.url());
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        String endpoint = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            endpoint = endpoint + "?" + uri.getRawQuery();
        }
        Duration connectTimeout = timeout.compareTo(Duration.ofSeconds(10)) < 0 ? timeout : Duration.ofSeconds(10);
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
                });
        return builder.build();
    }

    private McpClientTransport buildStdioTransport(
            StdioConfig stdioConfig, Map<String, String> secrets) {
        Map<String, String> stdioEnv = buildStdioEnvironment(secrets);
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

    private <T> T withPooledClient(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            boolean discovery,
            boolean allowOperationRetry,
            ClientOperation<T> operation) {
        if (closed) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "mcp_client_closed");
        }
        if (!poolProperties.enabled()) {
            return withEphemeralClient(config, secrets, timeout, discovery, operation);
        }
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        SessionKey key = new SessionKey(serverId, configFingerprint(config, safeSecrets));
        PooledAttempt<T> first = attemptPooledCall(
                key,
                config,
                safeSecrets,
                deadlineNanos,
                discovery,
                allowOperationRetry,
                operation);
        if (first.failure() == null) {
            return first.result();
        }
        if (!first.retryable() || closed) {
            throw mapAttemptFailure(first.failure(), discovery);
        }
        PooledAttempt<T> second = attemptPooledCall(
                key,
                config,
                safeSecrets,
                deadlineNanos,
                discovery,
                allowOperationRetry,
                operation);
        if (second.failure() == null) {
            return second.result();
        }
        throw mapAttemptFailure(second.failure(), discovery);
    }

    private <T> PooledAttempt<T> attemptPooledCall(
            SessionKey key,
            McpServerConfig config,
            Map<String, String> safeSecrets,
            long deadlineNanos,
            boolean discovery,
            boolean allowOperationRetry,
            ClientOperation<T> operation) {
        AcquiredSession acquired = null;
        SessionHandle handle = null;
        boolean initialized = false;
        try {
            acquired = acquireSession(key, config, safeSecrets, ticker.getAsLong());
            handle = acquired.handle();
            initializeSession(handle, config, safeSecrets, deadlineNanos, discovery);
            initialized = true;
            healthCheck(acquired, deadlineNanos, discovery);
            T result = operation.execute(handle.adapter(), deadlineNanos);
            return new PooledAttempt<>(result, null, false);
        } catch (Error error) {
            throw error;
        } catch (Throwable raw) {
            boolean retryable = handle != null
                    && handleAttemptFailure(
                            key,
                            handle,
                            initialized,
                            raw,
                            deadlineNanos,
                            discovery,
                            allowOperationRetry);
            return new PooledAttempt<>(null, raw, retryable);
        } finally {
            if (acquired != null) {
                completePendingHealthCheckIfAborted(acquired);
                releaseSession(acquired.handle());
            }
        }
    }

    private boolean handleAttemptFailure(
            SessionKey key,
            SessionHandle handle,
            boolean initialized,
            Throwable raw,
            long deadlineNanos,
            boolean discovery,
            boolean allowOperationRetry) {
        boolean withinBudget = System.nanoTime() < deadlineNanos;
        if (!initialized) {
            invalidateSession(key, handle);
            return withinBudget && isRetryableInitializeFailure(raw);
        }
        if (raw instanceof SessionUnhealthyException) {
            invalidateSession(key, handle);
            return withinBudget;
        }
        if (isTimeoutFailure(raw)) {
            invalidateSession(key, handle);
            return false;
        }
        if (isSessionInvalidFailure(raw)) {
            invalidateSession(key, handle);
            return allowOperationRetry && withinBudget;
        }
        if (shouldInvalidateAfterOperation(raw)) {
            invalidateSession(key, handle);
        }
        return false;
    }

    private static DomainException mapAttemptFailure(Throwable raw, boolean discovery) {
        if (raw instanceof DomainException domainException) {
            return domainException;
        }
        return mapTransportException(raw, discovery);
    }

    private void initializeSession(
            SessionHandle handle,
            McpServerConfig config,
            Map<String, String> safeSecrets,
            long deadlineNanos,
            boolean discovery) {
        if (handle.isInitialized()) {
            return;
        }
        synchronized (handle.initLock()) {
            if (handle.isInitialized()) {
                return;
            }
            ClientAdapter adapter = openClientWithProbe(
                    config, safeSecrets, POOL_REQUEST_TIMEOUT, deadlineNanos, discovery);
            handle.attachAdapter(adapter);
        }
    }

    private void completePendingHealthCheckIfAborted(AcquiredSession acquired) {
        CompletableFuture<Void> future = acquired.healthCheckFuture();
        if (acquired.healthCheckLeader() && future != null && !future.isDone()) {
            acquired.handle().completeHealthCheck(
                    future,
                    0L,
                    new SessionUnhealthyException(
                            new IllegalStateException("MCP health check aborted")));
        }
    }

    private void healthCheck(AcquiredSession acquired, long deadlineNanos, boolean discovery) {
        CompletableFuture<Void> future = acquired.healthCheckFuture();
        if (future == null) {
            return;
        }
        if (!acquired.healthCheckLeader()) {
            awaitHealthCheckFollower(future, deadlineNanos, discovery);
            return;
        }
        SessionHandle handle = acquired.handle();
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            SessionUnhealthyException unhealthy = new SessionUnhealthyException(timeoutException(discovery));
            handle.completeHealthCheck(future, 0L, unhealthy);
            throw timeoutException(discovery);
        }
        long healthDeadline = System.nanoTime() + Math.min(remaining, HEALTH_CHECK_TIMEOUT.toNanos());
        try {
            awaitWithinDeadline(handle.adapter().ping(healthDeadline), healthDeadline, false);
            handle.completeHealthCheck(future, ticker.getAsLong(), null);
        } catch (Exception e) {
            handleLeaderHealthCheckFailure(handle, future, e, deadlineNanos, discovery);
        }
    }

    private void handleLeaderHealthCheckFailure(
            SessionHandle handle,
            CompletableFuture<Void> future,
            Exception error,
            long deadlineNanos,
            boolean discovery) {
        if (isTimeoutFailure(error) && System.nanoTime() >= deadlineNanos) {
            handle.completeHealthCheck(future, 0L, new SessionUnhealthyException(error));
            throw error instanceof DomainException de ? de : timeoutException(discovery);
        }
        if (isMcpMethodNotFound(error)) {
            handle.markPingUnsupported();
            handle.completeHealthCheck(future, ticker.getAsLong(), null);
            return;
        }
        if (hasCause(error, McpError.class) || hasCause(error, McpException.class)) {
            handle.completeHealthCheck(future, ticker.getAsLong(), null);
            return;
        }
        SessionUnhealthyException unhealthy = new SessionUnhealthyException(error);
        handle.completeHealthCheck(future, 0L, unhealthy);
        throw unhealthy;
    }

    private static void awaitHealthCheckFollower(
            CompletableFuture<Void> future, long deadlineNanos, boolean discovery) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            throw timeoutException(discovery);
        }
        try {
            future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw timeoutException(discovery);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionUnhealthyException(e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new SessionUnhealthyException(cause != null ? cause : e);
        }
    }

    private AcquiredSession acquireSession(
            SessionKey key,
            McpServerConfig config,
            Map<String, String> secrets,
            long nowNanos) {
        if (closed) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "mcp_client_closed");
        }
        evictExpiredSessions(nowNanos);
        evictOtherServerConfigs(key);
        List<SessionHandle> toClose = new ArrayList<>();
        AtomicReference<AcquiredSession> acquiredRef = new AtomicReference<>();
        try {
            sessions.compute(
                    key,
                    (ignored, existing) -> {
                        if (closed) {
                            throw new DomainException(
                                    HttpStatus.SERVICE_UNAVAILABLE, "mcp_client_closed");
                        }
                        if (existing != null) {
                            McpSessionHandle.Acquired<ClientAdapter> raw = existing.tryAcquire(
                                    nowNanos,
                                    idleTimeoutNanos,
                                    ttlNanos,
                                    healthCheckIntervalNanos);
                            AcquiredSession reused = raw != null
                                    ? new AcquiredSession(
                                            (SessionHandle) raw.handle(),
                                            raw.healthCheckLeader(),
                                            raw.healthCheckFuture())
                                    : null;
                            if (reused != null) {
                                acquiredRef.set(reused);
                                return existing;
                            }
                            if (existing.retire()) {
                                toClose.add(existing);
                            }
                        }
                        SessionHandle created = new SessionHandle(nowNanos);
                        acquiredRef.set(new AcquiredSession(created, false, null));
                        return created;
                    });
        } finally {
            closeHandles(toClose);
        }
        enforceMaxSessions(key);
        return acquiredRef.get();
    }

    public void evictServerSessions(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : sessions.entrySet()) {
            if (serverId.equals(entry.getKey().serverId())
                    && sessions.remove(entry.getKey(), entry.getValue())
                    && entry.getValue().retire()) {
                toClose.add(entry.getValue());
            }
        }
        closeHandles(toClose);
    }

    private void evictOtherServerConfigs(SessionKey key) {
        String serverId = key.serverId();
        if (serverId == null) {
            return;
        }
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : sessions.entrySet()) {
            SessionKey existingKey = entry.getKey();
            if (serverId.equals(existingKey.serverId())
                    && !key.equals(existingKey)
                    && sessions.remove(existingKey, entry.getValue())
                    && entry.getValue().retire()) {
                toClose.add(entry.getValue());
            }
        }
        closeHandles(toClose);
    }

    private void evictExpiredSessions(long nowNanos) {
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : sessions.entrySet()) {
            SessionHandle handle = entry.getValue();
            if (!handle.isExpired(nowNanos, idleTimeoutNanos, ttlNanos)) {
                continue;
            }
            if (sessions.remove(entry.getKey(), handle) && handle.retire()) {
                toClose.add(handle);
            }
        }
        closeHandles(toClose);
    }

    private void enforceMaxSessions(SessionKey keepKey) {
        if (sessions.size() <= poolProperties.maxSessions()) {
            return;
        }
        List<Map.Entry<SessionKey, SessionHandle>> candidates = new ArrayList<>(sessions.entrySet());
        candidates.sort(
                (left, right) -> Long.compare(
                        left.getValue().lastUsedNanos(),
                        right.getValue().lastUsedNanos()));
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : candidates) {
            if (sessions.size() <= poolProperties.maxSessions()) {
                break;
            }
            if (entry.getKey().equals(keepKey) || !entry.getValue().retireIfIdle()) {
                continue;
            }
            sessions.remove(entry.getKey(), entry.getValue());
            toClose.add(entry.getValue());
        }
        closeHandles(toClose);
    }

    private void invalidateSession(SessionKey key, SessionHandle handle) {
        sessions.remove(key, handle);
        if (handle.closeNow()) {
            closeResources(handle);
        }
    }

    private void releaseSession(SessionHandle handle) {
        if (handle.releaseAndCheckClose(ticker.getAsLong())) {
            closeResources(handle);
        }
    }

    private void closeHandles(List<SessionHandle> handles) {
        for (SessionHandle handle : handles) {
            closeResources(handle);
        }
    }

    private void closeResources(SessionHandle handle) {
        ClientAdapter adapter = handle.detachAdapter();
        if (adapter != null) {
            adapter.close(true);
        }
        closedSessionCounter.incrementAndGet();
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

    @PreDestroy
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (evictionExecutor != null) {
            evictionExecutor.shutdownNow();
        }
        List<SessionHandle> handles = new ArrayList<>();
        for (SessionKey key : new ArrayList<>(sessions.keySet())) {
            SessionHandle handle = sessions.remove(key);
            if (handle != null && handle.closeNow()) {
                handles.add(handle);
            }
        }
        closeHandles(handles);
    }

    int sessionCount() {
        return sessions.size();
    }

    long closedSessionCount() {
        return closedSessionCounter.get();
    }

    void evictExpiredSessions() {
        evictExpiredSessions(ticker.getAsLong());
    }

    static String configFingerprint(McpServerConfig config, Map<String, String> secrets) {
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
        if (config instanceof StreamableHttpConfig httpConfig) {
            digestField(digest, "url", httpConfig.url());
        } else if (config instanceof StdioConfig stdioConfig) {
            digestStdioConfig(digest, stdioConfig);
        } else {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
        }
        digestSecrets(digest, secrets != null ? secrets : Map.of());
        return HexFormat.of().formatHex(digest.digest());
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

    static DomainException mapTransportException(Throwable ex, boolean discovery) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            DomainException mapped = mapSingleCause(cur, discovery);
            if (mapped != null) {
                return mapped;
            }
        }
        if (ex != null) {
            log.warn(
                    "mcp_protocol_failed discovery={} cause={} message={}",
                    discovery,
                    ex.getClass().getName(),
                    ex.getMessage());
        }
        return new DomainException(
                HttpStatus.BAD_GATEWAY,
                discovery ? "mcp_discovery_protocol_failed" : "mcp_tool_protocol_failed");
    }

    private static DomainException mapSingleCause(Throwable cur, boolean discovery) {
        if (cur instanceof DomainException de) {
            return de;
        }
        if (cur instanceof McpHttpClientTransportAuthorizationException authEx) {
            return mapAuthorizationException(authEx);
        }
        if (cur instanceof McpHttpStatusException statusEx) {
            return mapHttpStatusException(statusEx.statusCode());
        }
        if (cur instanceof SocketTimeoutException
                || cur instanceof TimeoutException
                || cur instanceof McpTimeoutException) {
            return timeoutException(discovery);
        }
        DomainException byMessage = mapMessageException(cur.getMessage(), discovery);
        if (byMessage != null) {
            return byMessage;
        }
        if (isTransientIoException(cur)) {
            return transientException(discovery);
        }
        return null;
    }

    private static DomainException mapHttpStatusException(int status) {
        if (status >= 300 && status < 400) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
        }
        if (status == 401 || status == 403) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
        }
        return null;
    }

    private static DomainException mapAuthorizationException(
            McpHttpClientTransportAuthorizationException authEx) {
        int status = authEx.getResponseInfo() != null ? authEx.getResponseInfo().statusCode() : 403;
        return mapHttpStatusException(status);
    }

    private static DomainException mapMessageException(String msg, boolean discovery) {
        if (msg == null) {
            return null;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (isRedirectMessage(msg, lower)) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
        }
        if (isAuthDeniedMessage(lower)) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
        }
        if (isOversizedMessage(lower)) {
            return new DomainException(
                    HttpStatus.BAD_GATEWAY,
                    discovery ? "mcp_discovery_result_invalid" : "mcp_tool_result_invalid");
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return timeoutException(discovery);
        }
        if (isTransientMessage(lower)) {
            return transientException(discovery);
        }
        return null;
    }

    private static boolean isRedirectMessage(String raw, String lower) {
        return lower.contains("301") || lower.contains("302") || lower.contains("303")
                || lower.contains("307") || lower.contains("308") || lower.contains("redirect")
                || raw.contains("DummyEvent[");
    }

    private static boolean isAuthDeniedMessage(String lower) {
        return lower.contains("401") || lower.contains("403")
                || lower.contains("unauthorized") || lower.contains("forbidden");
    }

    private static boolean isOversizedMessage(String lower) {
        return (lower.contains("max") && lower.contains("size"))
                || (lower.contains("exceed") && lower.contains("bytes"))
                || lower.contains("too large");
    }

    private static boolean isTransientMessage(String lower) {
        return lower.contains("429") || lower.contains("502") || lower.contains("503")
                || lower.contains("504") || lower.contains("connection reset")
                || lower.contains("broken pipe") || lower.contains("connection refused")
                || lower.contains("temporarily unavailable");
    }

    private static boolean isTransientIoException(Throwable cur) {
        return cur instanceof ConnectException
                || cur instanceof EOFException
                || cur instanceof ClosedChannelException
                || (cur instanceof IOException && !(cur instanceof FileNotFoundException));
    }

    private static DomainException timeoutException(boolean discovery) {
        return new DomainException(
                HttpStatus.GATEWAY_TIMEOUT,
                discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
    }

    private static DomainException transientException(boolean discovery) {
        return new DomainException(
                HttpStatus.BAD_GATEWAY,
                discovery ? "mcp_discovery_transient_failed" : "mcp_tool_transient_failed");
    }

    private static boolean isRetryableInitializeFailure(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (isNonRetryableInitializeCause(cur)) {
                return false;
            }
            if (cur.getMessage() != null && isNonRetryableInitializeMessage(cur.getMessage())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNonRetryableInitializeCause(Throwable cur) {
        return cur instanceof DomainException
                || cur instanceof McpError
                || cur instanceof McpException
                || cur instanceof McpHttpClientTransportAuthorizationException
                || cur instanceof McpHttpStatusException
                || cur instanceof McpTimeoutException
                || cur instanceof SocketTimeoutException
                || cur instanceof TimeoutException;
    }

    private static boolean isNonRetryableInitializeMessage(String message) {
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("timeout")
                || lower.contains("timed out")
                || isRedirectMessage(message, lower)
                || isAuthDeniedMessage(lower)
                || isOversizedMessage(lower);
    }

    private static boolean isSessionInvalidFailure(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (cur instanceof DomainException) {
                return false;
            }
            if (cur instanceof McpTransportSessionNotFoundException
                    || cur instanceof ClosedChannelException || cur instanceof EOFException
                    || cur.getClass().getSimpleName().contains("SessionNotFound")) {
                return true;
            }
            if (messageIndicatesSessionInvalid(cur.getMessage())) {
                return true;
            }
        }
        return false;
    }

    private static boolean messageIndicatesSessionInvalid(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("session not found")
                || lower.contains("session expired")
                || lower.contains("session id not found")
                || lower.contains("invalid session")
                || lower.contains("session terminated")
                || lower.contains("session with server terminated")
                || lower.contains("transport closed")
                || lower.contains("client is closed")
                || lower.contains("connection closed")
                || lower.contains("connection reset")
                || lower.contains("broken pipe")
                || lower.contains("failed to enqueue message")
                || lower.contains("session closed");
    }

    private static boolean isTimeoutFailure(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (cur instanceof DomainException domainException) {
                if (domainException.getStatus() == HttpStatus.GATEWAY_TIMEOUT
                        || (domainException.getCode() != null
                                && domainException.getCode().contains("timeout"))) {
                    return true;
                }
                continue;
            }
            if (cur instanceof SocketTimeoutException
                    || cur instanceof TimeoutException
                    || cur instanceof McpTimeoutException) {
                return true;
            }
            String message = cur.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("timed out") || lower.contains("timeout")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean shouldInvalidateAfterOperation(Throwable raw) {
        if (raw instanceof DomainException) {
            return false;
        }
        return !hasCause(raw, McpError.class) && !hasCause(raw, McpException.class);
    }

    private static boolean isMcpMethodNotFound(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (cur instanceof McpError e && e.getJsonRpcError() != null && e.getJsonRpcError().code() == -32601) {
                return true;
            }
            if (cur instanceof McpException e && e.error() != null
                    && Integer.valueOf(-32601).equals(e.error().code())) {
                return true;
            }
            if (cur.getMessage() != null && cur.getMessage().toLowerCase(Locale.ROOT).contains("method not found")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCause(Throwable raw, Class<? extends Throwable> type) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                return true;
            }
        }
        return false;
    }

    private static final class SessionUnhealthyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        SessionUnhealthyException(Throwable cause) {
            super("MCP session health check failed", cause);
        }
    }

    private interface ClientAdapter {
        List<DiscoveredMcpTool> listTools(long deadlineNanos);

        JsonNode callTool(String remoteName, Map<String, Object> arguments, long deadlineNanos);

        Mono<Void> ping(long healthDeadlineNanos);

        void close(boolean graceful);
    }

    private static final class ClassicClientAdapter implements ClientAdapter {
        private final BuiltClient built;

        ClassicClientAdapter(BuiltClient built) {
            this.built = built;
        }

        @Override
        public List<DiscoveredMcpTool> listTools(long deadlineNanos) {
            return collectClassicDiscoveredTools(built.client(), deadlineNanos);
        }

        @Override
        public JsonNode callTool(String remoteName, Map<String, Object> arguments, long deadlineNanos) {
            McpSchema.CallToolRequest request = McpSchema.CallToolRequest.builder(remoteName)
                    .arguments(arguments)
                    .build();
            String operatorId = McpIdentitySigner.currentOperatorId();
            reactor.core.publisher.Mono<McpSchema.CallToolResult> callMono = built.client().callTool(request);
            if (operatorId != null && !operatorId.isBlank()) {
                callMono = callMono.contextWrite(
                        ctx -> ctx.put(
                                io.modelcontextprotocol.common.McpTransportContext.KEY,
                                io.modelcontextprotocol.common.McpTransportContext.create(
                                        Map.of(McpIdentitySigner.REACTOR_CONTEXT_OPERATOR_KEY, operatorId))));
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

    private static final class ModernClientAdapter implements ClientAdapter {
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

    private record PooledAttempt<T>(T result, Throwable failure, boolean retryable) {
    }

    private record AcquiredSession(
            SessionHandle handle,
            boolean healthCheckLeader,
            CompletableFuture<Void> healthCheckFuture) {
    }

    private record SessionKey(String serverId, String fingerprint) {
        @Override
        public String toString() {
            return "SessionKey[serverId=" + serverId + ", fingerprint=<redacted>]";
        }
    }

    static DiscoveredMcpTool convertTool(McpSchema.Tool tool) {
        if (tool == null || tool.name() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        return McpModernProtocolSupport.convertValidatedTool(
                tool.name(),
                tool.description(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations() != null ? tool.annotations().destructiveHint() : null,
                tool.annotations() != null ? tool.annotations().readOnlyHint() : null);
    }

    static ToolSideEffectLevel resolveSideEffectLevel(McpSchema.ToolAnnotations annotations) {
        if (annotations == null) {
            return ToolSideEffectLevel.UNKNOWN;
        }
        return McpModernProtocolSupport.resolveSideEffectHints(
                annotations.destructiveHint(), annotations.readOnlyHint());
    }
}
