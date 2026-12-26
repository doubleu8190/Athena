package com.athena.mcp.client;

import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 受控 MCP 客户端门面：编排调用上下文、会话池与连接器。
 */
@Component
public class McpTransportClient {

    public static final int MAX_DISCOVERY_PAGES = 100;
    public static final int MAX_DISCOVERED_TOOLS = 200;

    private final Duration deadline;
    private final DefaultMcpClientConnector connector;
    private final McpSessionPool sessionPool;

    @Autowired
    public McpTransportClient(
            McpProperties mcpProperties,
            OkHttpClient okHttpClient,
            McpSessionPoolProperties poolProperties,
            SecurityProperties securityProperties) {
        this(
                DefaultMcpClientConnector.parseAllowedEnvNames(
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
        this.deadline = Objects.requireNonNull(deadline, "deadline must not be null");
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive");
        }
        SSLContext resolvedSslContext =
                customSslContext != null ? customSslContext : extractSslContext(okHttpClient);
        String resolvedSecret =
                (globalIdentitySigningSecret != null && !globalIdentitySigningSecret.isBlank())
                        ? globalIdentitySigningSecret.trim()
                        : null;
        this.connector = new DefaultMcpClientConnector(
                allowedStdioBaseEnvNames,
                hostEnvironment,
                resolvedSslContext,
                resolvedSecret,
                maxResponseBytes);
        this.sessionPool = new McpSessionPool(connector, poolProperties, ticker);
    }

    public Duration getDeadline() {
        return deadline;
    }

    public int getMaxResponseBytes() {
        return connector.getMaxResponseBytes();
    }

    public Set<String> getAllowedStdioBaseEnvNames() {
        return connector.getAllowedStdioBaseEnvNames();
    }

    public List<DiscoveredMcpTool> discover(
            String serverId, McpServerConfig config, Map<String, String> secrets) {
        return sessionPool.execute(
                serverId,
                config,
                secrets,
                deadline,
                true,
                true,
                McpClientAdapter::listTools);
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
            String idempotencyKey,
            ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        if (effectiveControl.isCancelled()) {
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "mcp_tool_cancelled");
        }
        Duration effectiveTimeout = timeout != null ? timeout : deadline;
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        try (AutoCloseable controlScope = McpAwaitSupport.bindScope(effectiveControl);
                McpIdentitySigner.ScopedOperator ignoredOp = McpIdentitySigner.bindOperator(operatorId);
                McpIdentitySigner.ScopedIdempotencyKey ignoredIdem =
                        McpIdentitySigner.bindIdempotencyKey(idempotencyKey)) {
            return sessionPool.execute(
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

    public void evictServerSessions(String serverId) {
        sessionPool.evictServerSessions(serverId);
    }

    @PreDestroy
    public void close() {
        sessionPool.close();
    }

    Map<String, String> buildStdioEnvironment(Map<String, String> serverCredentials) {
        return connector.buildStdioEnvironment(serverCredentials);
    }

    int sessionCount() {
        return sessionPool.sessionCount();
    }

    long closedSessionCount() {
        return sessionPool.closedSessionCount();
    }

    void evictExpiredSessions() {
        sessionPool.evictExpiredSessions();
    }

    static String configFingerprint(McpServerConfig config, Map<String, String> secrets) {
        return DefaultMcpClientConnector.computeConfigFingerprint(config, secrets);
    }

    static DomainException mapTransportException(Throwable ex, boolean discovery) {
        return McpTransportExceptionMapper.mapTransportException(ex, discovery);
    }

    static DiscoveredMcpTool convertTool(McpSchema.Tool tool) {
        return McpToolConverter.convertTool(tool);
    }

    static ToolSideEffectLevel resolveSideEffectLevel(McpSchema.ToolAnnotations annotations) {
        return McpToolConverter.resolveSideEffectLevel(annotations);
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
}
