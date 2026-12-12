package com.athena.mcp.client;

import com.athena.config.AthenaProperties;
import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.tool.enums.ToolSideEffectLevel;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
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
import java.util.Set;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 受控 MCP 客户端适配器（基于官方 io.modelcontextprotocol.sdk:mcp-core），保留环境变量白名单、禁止重定向、响应大小与超时门禁。
 */
@Component
public class McpTransportClient {

    public static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_DISCOVERY_PAGES = 100;
    public static final int MAX_DISCOVERED_TOOLS = 200;

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final JacksonMcpJsonMapper MCP_JSON_MAPPER = new JacksonMcpJsonMapper(JSON_MAPPER);

    private final Set<String> allowedStdioBaseEnvNames;
    private final Map<String, String> stdioBaseEnvironment;
    private final SSLContext customSslContext;
    private final Duration deadline;
    private final int maxResponseBytes;

    @Autowired
    public McpTransportClient(AthenaProperties properties, OkHttpClient okHttpClient) {
        this(
                parseAllowedEnvNames(
                        properties != null && properties.getMcp() != null
                                ? properties.getMcp().getStdioBaseEnvNames()
                                : null),
                System.getenv(),
                okHttpClient,
                DEFAULT_DEADLINE,
                DEFAULT_MAX_RESPONSE_BYTES);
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
        this.deadline = deadline != null ? deadline : DEFAULT_DEADLINE;
        this.maxResponseBytes = maxResponseBytes;
    }

    private static SSLContext extractSslContext(OkHttpClient okHttpClient) {
        if (okHttpClient == null || okHttpClient.x509TrustManager() == null) {
            return null;
        }
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {okHttpClient.x509TrustManager()}, new SecureRandom());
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
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        try (McpSyncClient client = buildClient(config, safeSecrets, deadline)) {
            client.initialize();
            List<DiscoveredMcpTool> collector = new ArrayList<>();
            String cursor = null;
            for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
                McpSchema.ListToolsResult pageResult =
                        cursor == null ? client.listTools() : client.listTools(cursor);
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
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw mapTransportException(e, true);
        }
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
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        try (McpSyncClient client = buildClient(config, safeSecrets, effectiveTimeout)) {
            client.initialize();
            McpSchema.CallToolResult result =
                    client.callTool(new McpSchema.CallToolRequest(remoteName, safeArgs));
            if (result == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_tool_protocol_failed");
            }
            return JSON_MAPPER.valueToTree(result);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw mapTransportException(e, false);
        }
    }

    private McpSyncClient buildClient(
            McpServerConfig config, Map<String, String> secrets, Duration timeout) {
        McpClientTransport transport;
        if (config instanceof StreamableHttpConfig httpConfig) {
            java.net.URI uri = java.net.URI.create(httpConfig.url());
            String origin = uri.getScheme() + "://" + uri.getRawAuthority();
            String endpoint = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                endpoint = endpoint + "?" + uri.getRawQuery();
            }
            HttpClientStreamableHttpTransport.Builder builder =
                    HttpClientStreamableHttpTransport.builder(origin)
                            .endpoint(endpoint)
                            .jsonMapper(MCP_JSON_MAPPER)
                            .openConnectionOnStartup(false)
                            .resumableStreams(false)
                            .maxResponseSize(maxResponseBytes)
                            .connectTimeout(Duration.ofSeconds(10))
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
            transport = builder.build();
        } else if (config instanceof StdioConfig stdioConfig) {
            Map<String, String> stdioEnv = buildStdioEnvironment(secrets);
            ServerParameters params =
                    ServerParameters.builder(stdioConfig.command())
                            .args(stdioConfig.args() != null ? stdioConfig.args() : List.of())
                            .env(stdioEnv)
                            .build();
            // ServerParameters 默认会注入 HOME/PATH/USER 等宿主环境变量，这里一并清空后仅保留白名单与密钥
            params.getEnv().clear();
            params.getEnv().putAll(stdioEnv);
            String cwd = stdioConfig.cwd();
            transport =
                    new StdioClientTransport(params, MCP_JSON_MAPPER) {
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
        } else {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
        }
        return McpClient.sync(transport)
                .requestTimeout(timeout)
                .initializationTimeout(timeout)
                .jsonSchemaValidator(
                        (schema, obj) ->
                                io.modelcontextprotocol.json.schema.JsonSchemaValidator
                                        .ValidationResponse.asValid(null))
                .build();
    }

    static DomainException mapTransportException(Throwable ex, boolean discovery) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof DomainException de) {
                return de;
            }
            if (cur instanceof McpHttpClientTransportAuthorizationException authEx) {
                int status =
                        authEx.getResponseInfo() != null
                                ? authEx.getResponseInfo().statusCode()
                                : 403;
                if (status >= 300 && status < 400) {
                    return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
                }
                if (status == 401 || status == 403) {
                    return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
                }
            }
            if (cur instanceof SocketTimeoutException || cur instanceof TimeoutException) {
                return new DomainException(
                        HttpStatus.GATEWAY_TIMEOUT,
                        discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("301")
                        || lower.contains("302")
                        || lower.contains("303")
                        || lower.contains("307")
                        || lower.contains("308")
                        || lower.contains("redirect")
                        || msg.contains("DummyEvent[")) {
                    return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
                }
                if (lower.contains("401") || lower.contains("403") || lower.contains("unauthorized") || lower.contains("forbidden")) {
                    return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
                }
                if (lower.contains("max") && lower.contains("size")
                        || lower.contains("exceed") && lower.contains("bytes")
                        || lower.contains("too large")) {
                    return new DomainException(
                            HttpStatus.BAD_GATEWAY,
                            discovery ? "mcp_discovery_result_invalid" : "mcp_tool_result_invalid");
                }
                if (lower.contains("timed out") || lower.contains("timeout")) {
                    return new DomainException(
                            HttpStatus.GATEWAY_TIMEOUT,
                            discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
                }
                if (lower.contains("429")
                        || lower.contains("502")
                        || lower.contains("503")
                        || lower.contains("504")
                        || lower.contains("connection reset")
                        || lower.contains("broken pipe")
                        || lower.contains("connection refused")
                        || lower.contains("temporarily unavailable")) {
                    return new DomainException(
                            HttpStatus.BAD_GATEWAY,
                            discovery ? "mcp_discovery_transient_failed" : "mcp_tool_transient_failed");
                }
            }
            if (cur instanceof ConnectException
                    || cur instanceof EOFException
                    || cur instanceof ClosedChannelException
                    || (cur instanceof IOException && !(cur instanceof FileNotFoundException))) {
                return new DomainException(
                        HttpStatus.BAD_GATEWAY,
                        discovery ? "mcp_discovery_transient_failed" : "mcp_tool_transient_failed");
            }
        }
        return new DomainException(
                HttpStatus.BAD_GATEWAY,
                discovery ? "mcp_discovery_protocol_failed" : "mcp_tool_protocol_failed");
    }

    static DiscoveredMcpTool convertTool(McpSchema.Tool tool) {
        if (tool == null || tool.name() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        String remoteName = tool.name();
        if (remoteName.isEmpty()
                || remoteName.length() > McpModels.MAX_REMOTE_NAME_LENGTH
                || containsControlChar(remoteName)) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        String rawDesc = tool.description() != null ? tool.description() : "";
        String cleanDesc = stripControlChars(rawDesc);
        if (cleanDesc.length() > McpModels.MAX_TOOL_DESCRIPTION_LENGTH) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        if (tool.inputSchema() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> schemaMap = JSON_MAPPER.convertValue(tool.inputSchema(), Map.class);
        Object typeVal = schemaMap.getOrDefault("type", "object");
        if (!"object".equals(typeVal)) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        try {
            byte[] schemaBytes = JSON_MAPPER.writeValueAsBytes(schemaMap);
            if (schemaBytes.length > McpModels.MAX_TOOL_SCHEMA_BYTES) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        return new DiscoveredMcpTool(
                remoteName, cleanDesc, schemaMap, resolveSideEffectLevel(tool.annotations()));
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

    private static boolean containsControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.getType(s.charAt(i)) == Character.CONTROL) {
                return true;
            }
        }
        return false;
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
