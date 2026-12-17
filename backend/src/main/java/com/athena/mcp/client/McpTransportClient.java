package com.athena.mcp.client;

import com.athena.common.CommonUtils;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.model.McpModels;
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
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.channels.ClosedChannelException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import okhttp3.OkHttpClient;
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

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final JacksonMcpJsonMapper MCP_JSON_MAPPER = new JacksonMcpJsonMapper(JSON_MAPPER);

    private final Set<String> allowedStdioBaseEnvNames;
    private final Map<String, String> stdioBaseEnvironment;
    private final SSLContext customSslContext;
    private final Duration deadline;
    // 仅作用于 Streamable HTTP 响应体上限；Stdio 子进程传输不适用该限制
    private final int maxResponseBytes;

    @Autowired
    public McpTransportClient(McpProperties mcpProperties, OkHttpClient okHttpClient) {
        this(
                parseAllowedEnvNames(
                        mcpProperties != null ? mcpProperties.stdioBaseEnvNames() : null),
                System.getenv(),
                okHttpClient,
                resolveDeadline(mcpProperties),
                resolveMaxResponseBytes(mcpProperties));
    }

    McpTransportClient(
            Set<String> allowedStdioBaseEnvNames,
            Map<String, String> hostEnvironment,
            OkHttpClient okHttpClient,
            Duration deadline,
            int maxResponseBytes) {
        this.allowedStdioBaseEnvNames = Set.copyOf(allowedStdioBaseEnvNames);
        this.stdioBaseEnvironment = filterBaseEnvironment(this.allowedStdioBaseEnvNames, hostEnvironment);
        this.customSslContext = extractSslContext(okHttpClient);
        this.deadline = Objects.requireNonNull(deadline, "deadline must not be null");
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive");
        }
        this.maxResponseBytes = maxResponseBytes;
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
        return withInitializedClient(config, secrets, deadline, true, McpTransportClient::collectDiscoveredTools);
    }

    private static List<DiscoveredMcpTool> collectDiscoveredTools(
            McpAsyncClient client, long deadlineNanos) {
        List<DiscoveredMcpTool> collector = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
            Mono<McpSchema.ListToolsResult> pageCall =
                    cursor == null ? client.listTools() : client.listTools(cursor);
            McpSchema.ListToolsResult pageResult =
                    awaitWithinDeadline(pageCall, deadlineNanos, true);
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
     * 调用远端 MCP 工具并返回 JSON-RPC result 对象。
     */
    public JsonNode callTool(
            McpServerConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout) {
        Duration effectiveTimeout = timeout != null ? timeout : deadline;
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        return withInitializedClient(
                config,
                secrets,
                effectiveTimeout,
                false,
                (client, deadlineNanos) -> {
                    McpSchema.CallToolResult result =
                            awaitWithinDeadline(
                                    client.callTool(new McpSchema.CallToolRequest(remoteName, safeArgs)),
                                    deadlineNanos,
                                    false);
                    if (result == null) {
                        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_tool_protocol_failed");
                    }
                    return JSON_MAPPER.valueToTree(result);
                });
    }

    @FunctionalInterface
    private interface ClientOperation<T> {
        T execute(McpAsyncClient client, long deadlineNanos);
    }

    private <T> T withInitializedClient(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            boolean discovery,
            ClientOperation<T> operation) {
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        McpAsyncClient client = null;
        try {
            client = buildClient(config, safeSecrets, timeout);
            awaitWithinDeadline(client.initialize(), deadlineNanos, discovery);
            return operation.execute(client, deadlineNanos);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw mapTransportException(e, discovery);
        } finally {
            if (client != null) {
                client.close();
            }
        }
    }

    private static <T> T awaitWithinDeadline(
            Mono<T> operation, long deadlineNanos, boolean discovery) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw timeoutException(discovery);
        }
        try {
            return operation.block(Duration.ofNanos(remainingNanos));
        } catch (IllegalStateException e) {
            String msg = e.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("timeout")) {
                throw timeoutException(discovery);
            }
            throw e;
        }
    }

    private McpAsyncClient buildClient(
            McpServerConfig config, Map<String, String> secrets, Duration timeout) {
        McpClientTransport transport;
        if (config instanceof StreamableHttpConfig httpConfig) {
            transport = buildStreamableHttpTransport(httpConfig, secrets, timeout);
        } else if (config instanceof StdioConfig stdioConfig) {
            transport = buildStdioTransport(stdioConfig, secrets);
        } else {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
        }
        return McpClient.async(transport)
                .requestTimeout(timeout)
                .initializationTimeout(timeout)
                .jsonSchemaValidator(
                        (schema, obj) -> io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse
                                .asValid(null))
                .build();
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
        if (!secrets.isEmpty()) {
            builder.httpRequestCustomizer(
                    (req, method, endpointUri, body, ctx) -> secrets.forEach(req::header));
        }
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

    static DomainException mapTransportException(Throwable ex, boolean discovery) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            DomainException mapped = mapSingleCause(cur, discovery);
            if (mapped != null) {
                return mapped;
            }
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
        if (cur instanceof SocketTimeoutException || cur instanceof TimeoutException) {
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

    private static DomainException mapAuthorizationException(
            McpHttpClientTransportAuthorizationException authEx) {
        int status = authEx.getResponseInfo() != null ? authEx.getResponseInfo().statusCode() : 403;
        if (status >= 300 && status < 400) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
        }
        if (status == 401 || status == 403) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
        }
        return null;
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
        return lower.contains("301")
                || lower.contains("302")
                || lower.contains("303")
                || lower.contains("307")
                || lower.contains("308")
                || lower.contains("redirect")
                || raw.contains("DummyEvent[");
    }

    private static boolean isAuthDeniedMessage(String lower) {
        return lower.contains("401")
                || lower.contains("403")
                || lower.contains("unauthorized")
                || lower.contains("forbidden");
    }

    private static boolean isOversizedMessage(String lower) {
        return (lower.contains("max") && lower.contains("size"))
                || (lower.contains("exceed") && lower.contains("bytes"))
                || lower.contains("too large");
    }

    private static boolean isTransientMessage(String lower) {
        return lower.contains("429")
                || lower.contains("502")
                || lower.contains("503")
                || lower.contains("504")
                || lower.contains("connection reset")
                || lower.contains("broken pipe")
                || lower.contains("connection refused")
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

    static DiscoveredMcpTool convertTool(McpSchema.Tool tool) {
        if (tool == null || tool.name() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        String remoteName = tool.name();
        if (remoteName.isEmpty()
                || remoteName.length() > McpModels.MAX_REMOTE_NAME_LENGTH
                || CommonUtils.containsControlChar(remoteName)) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        String rawDesc = tool.description() != null ? tool.description() : "";
        String cleanDesc = stripControlChars(rawDesc);
        if (cleanDesc.length() > McpModels.MAX_TOOL_DESCRIPTION_LENGTH) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        Map<String, Object> inputSchema = validateAndConvertInputSchema(tool);
        Map<String, Object> outputSchema = validateAndConvertOutputSchema(tool);
        return new DiscoveredMcpTool(
                remoteName, cleanDesc, inputSchema, outputSchema, resolveSideEffectLevel(tool.annotations()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> validateAndConvertInputSchema(McpSchema.Tool tool) {
        if (tool.inputSchema() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        Map<String, Object> schemaMap = JSON_MAPPER.convertValue(tool.inputSchema(), Map.class);
        if (!"object".equals(schemaMap.getOrDefault("type", "object"))) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        validateSchemaBytes(schemaMap, "mcp_discovery_tool_invalid");
        return schemaMap;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> validateAndConvertOutputSchema(McpSchema.Tool tool) {
        if (tool.outputSchema() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_output_schema_invalid");
        }
        Map<String, Object> schemaMap;
        try {
            schemaMap = JSON_MAPPER.convertValue(tool.outputSchema(), Map.class);
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_output_schema_invalid");
        }
        if (schemaMap == null || !"object".equals(schemaMap.get("type"))) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_output_schema_invalid");
        }
        validateSchemaBytes(schemaMap, "mcp_discovery_output_schema_invalid");
        return schemaMap;
    }

    private static void validateSchemaBytes(Map<String, Object> schemaMap, String errorCode) {
        try {
            byte[] schemaBytes = JSON_MAPPER.writeValueAsBytes(schemaMap);
            if (schemaBytes.length > McpModels.MAX_TOOL_SCHEMA_BYTES) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, errorCode);
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, errorCode);
        }
    }

    static ToolSideEffectLevel resolveSideEffectLevel(McpSchema.ToolAnnotations annotations) {
        if (annotations == null) {
            return ToolSideEffectLevel.UNKNOWN;
        }
        if (Boolean.TRUE.equals(annotations.destructiveHint())) {
            return ToolSideEffectLevel.WRITE;
        }
        if (Boolean.TRUE.equals(annotations.readOnlyHint())) {
            return ToolSideEffectLevel.READ_ONLY;
        }
        if (Boolean.FALSE.equals(annotations.readOnlyHint())) {
            return ToolSideEffectLevel.WRITE;
        }
        return ToolSideEffectLevel.UNKNOWN;
    }


    private static String stripControlChars(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.getType(ch) != Character.CONTROL) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
