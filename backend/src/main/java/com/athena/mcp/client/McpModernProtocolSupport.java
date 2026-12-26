package com.athena.mcp.client;

import com.athena.common.CommonUtils;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpInvalidResultException;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpStatusException;
import io.modelcontextprotocol.modern.client.transport.McpTransportRequest;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 封装 MCP Modern (2026-07-28) 无状态协议的客户端构建、工具发现、调用与异常判定。
 */
final class McpModernProtocolSupport {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final JacksonMcpJsonMapper MCP_JSON_MAPPER = new JacksonMcpJsonMapper(JSON_MAPPER);
    private static final Duration CLOSE_TIMEOUT = Duration.ofMillis(500);

    private McpModernProtocolSupport() {
    }

    static ModernBuiltClient buildClient(
            McpServerConfig config,
            Map<String, String> secrets,
            Map<String, String> stdioEnv,
            Duration timeout,
            int maxResponseBytes,
            SSLContext customSslContext,
            String globalIdentitySigningSecret) {
        McpClientTransport transport = null;
        try {
            if (config instanceof StreamableHttpConfig httpConfig) {
                transport = buildHttpTransport(
                        httpConfig,
                        secrets,
                        timeout,
                        maxResponseBytes,
                        customSslContext,
                        globalIdentitySigningSecret);
            } else if (config instanceof StdioConfig stdioConfig) {
                transport = buildStdioTransport(stdioConfig, stdioEnv);
            } else {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
            }
            McpAsyncClient client = McpClient.async(transport)
                    .jsonMapper(MCP_JSON_MAPPER)
                    .roundTimeout(timeout)
                    .callTimeout(timeout)
                    .maxListPages(McpTransportClient.MAX_DISCOVERY_PAGES)
                    .build();
            return new ModernBuiltClient(client, transport);
        } catch (RuntimeException e) {
            if (transport != null) {
                closeTransport(transport);
            }
            throw e;
        }
    }

    private static McpClientTransport buildHttpTransport(
            StreamableHttpConfig httpConfig,
            Map<String, String> secrets,
            Duration timeout,
            int maxResponseBytes,
            SSLContext customSslContext,
            String globalIdentitySigningSecret) {
        URI uri = URI.create(httpConfig.url());
        Duration connectTimeout = timeout.compareTo(Duration.ofSeconds(10)) < 0 ? timeout : Duration.ofSeconds(10);
        String signingSecret = McpIdentitySigner.resolveSigningSecret(secrets, globalIdentitySigningSecret);
        HttpClientMcpTransport.Builder builder = HttpClientMcpTransport.builder(uri)
                .jsonMapper(MCP_JSON_MAPPER)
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
        builder.requestCustomizer(
                (req, headers, ctx) -> Mono.deferContextual(reactorCtx -> {
                    secrets.forEach((k, v) -> {
                        if (!McpIdentitySigner.isInternalSecretHeader(k)) {
                            headers.set(k, v);
                        }
                    });
                    String opId = reactorCtx.getOrDefault(
                            McpIdentitySigner.REACTOR_CONTEXT_OPERATOR_KEY,
                            McpIdentitySigner.currentOperatorId());
                    if (opId != null && !opId.isBlank() && signingSecret != null) {
                        String routePath = McpIdentitySigner.normalizeRoutePath(uri);
                        McpIdentitySigner.SignedHeaders signed = McpIdentitySigner.sign(
                                signingSecret, opId, "POST", routePath, java.time.Instant.now());
                        headers.set(McpIdentitySigner.HEADER_OPERATOR_ID, signed.operatorId());
                        headers.set(McpIdentitySigner.HEADER_TIMESTAMP, signed.timestamp());
                        headers.set(McpIdentitySigner.HEADER_SIGNATURE, signed.signature());
                    }
                    String idemKey = reactorCtx.getOrDefault(
                            McpIdentitySigner.REACTOR_CONTEXT_IDEMPOTENCY_KEY,
                            McpIdentitySigner.currentIdempotencyKey());
                    if (idemKey != null && !idemKey.isBlank()) {
                        headers.set(McpIdentitySigner.HEADER_IDEMPOTENCY_KEY, idemKey);
                    }
                    return Mono.empty();
                }));
        return builder.build();
    }

    private static McpClientTransport buildStdioTransport(
            StdioConfig stdioConfig, Map<String, String> stdioEnv) {
        List<String> cmd = new ArrayList<>();
        cmd.add(stdioConfig.command());
        if (stdioConfig.args() != null) {
            cmd.addAll(stdioConfig.args());
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().clear();
        pb.environment().putAll(stdioEnv);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        String cwd = stdioConfig.cwd();
        if (cwd != null && !cwd.isBlank()) {
            pb.directory(new File(cwd));
        }
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to start modern MCP stdio process", e);
        }
        try {
            StdioMcpClientTransport transport = StdioMcpClientTransport.builder(
                    process.getInputStream(), process.getOutputStream())
                    .jsonMapper(MCP_JSON_MAPPER)
                    .shutdownTimeout(CLOSE_TIMEOUT)
                    .start();
            return new ProcessBoundModernStdioTransport(transport, process);
        } catch (RuntimeException e) {
            destroyProcess(process);
            throw e;
        }
    }

    static List<DiscoveredMcpTool> listTools(McpAsyncClient client, long deadlineNanos) {
        List<DiscoveredMcpTool> collector = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < McpTransportClient.MAX_DISCOVERY_PAGES; page++) {
            McpAsyncClient.ListSpec<McpSchema.ListToolsResult> spec = client.tools();
            if (cursor != null) {
                spec = spec.cursor(cursor);
            }
            Duration remaining = remainingTimeout(deadlineNanos, true);
            McpSchema.ListToolsResult pageResult = awaitWithinDeadline(
                    spec.roundTimeout(remaining).callTimeout(remaining).list(),
                    deadlineNanos,
                    true);
            if (pageResult == null || pageResult.tools() == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
            if (collector.size() + pageResult.tools().size() > McpTransportClient.MAX_DISCOVERED_TOOLS) {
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

    static JsonNode callTool(
            McpAsyncClient client,
            String remoteName,
            Map<String, Object> arguments,
            long deadlineNanos) {
        Duration remaining = remainingTimeout(deadlineNanos, false);
        String operatorId = McpIdentitySigner.currentOperatorId();
        String idempotencyKey = McpIdentitySigner.currentIdempotencyKey();
        Mono<McpSchema.CallToolOutcome> callMono = client.tool(remoteName)
                .arguments(arguments)
                .roundTimeout(remaining)
                .callTimeout(remaining)
                .callOnce();
        if (operatorId != null && !operatorId.isBlank()) {
            callMono = callMono.contextWrite(
                    ctx -> ctx.put(McpIdentitySigner.REACTOR_CONTEXT_OPERATOR_KEY, operatorId));
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            callMono = callMono.contextWrite(
                    ctx -> ctx.put(McpIdentitySigner.REACTOR_CONTEXT_IDEMPOTENCY_KEY, idempotencyKey));
        }
        McpSchema.CallToolOutcome outcome = awaitWithinDeadline(callMono, deadlineNanos, false);
        if (outcome instanceof McpSchema.CallToolResult result) {
            return JSON_MAPPER.valueToTree(result);
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_tool_protocol_failed");
    }

    static Mono<Void> ping(ModernBuiltClient built) {
        if (built.transport() instanceof ProcessBoundModernStdioTransport stdio
                && !stdio.isProcessAlive()) {
            return Mono.error(new EOFException("Modern MCP stdio process exited"));
        }
        return Mono.empty();
    }

    static boolean supportsLatestVersion(McpSchema.DiscoverResult result) {
        return result != null
                && result.supportedVersions() != null
                && result.supportedVersions().contains(McpSchema.LATEST_PROTOCOL_VERSION);
    }

    static boolean shouldFallbackToClassic(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            Boolean decision = evaluateFallbackCause(cur);
            if (decision != null) {
                return decision;
            }
        }
        return false;
    }

    private static Boolean evaluateFallbackCause(Throwable cur) {
        if (isNonFallbackType(cur)) {
            return Boolean.FALSE;
        }
        if (cur instanceof McpHttpStatusException statusEx) {
            return isFallbackHttpStatus(statusEx.statusCode());
        }
        if (cur instanceof McpException mcpEx) {
            return isFallbackRpcError(mcpEx);
        }
        if (cur instanceof McpInvalidResultException
                || cur instanceof JsonRpc.InvalidMessageException) {
            return Boolean.TRUE;
        }
        return evaluateFallbackMessage(cur.getMessage());
    }

    private static boolean isNonFallbackType(Throwable cur) {
        return cur instanceof DomainException
                || cur instanceof McpTimeoutException
                || cur instanceof SocketTimeoutException
                || cur instanceof TimeoutException;
    }

    private static boolean isFallbackHttpStatus(int status) {
        if (status == 401 || status == 403 || (status >= 300 && status < 400)) {
            return false;
        }
        return status == 400
                || status == 404
                || status == 405
                || status == 406
                || status == 415
                || status == 422;
    }

    private static boolean isFallbackRpcError(McpException mcpEx) {
        if (mcpEx.error() == null || mcpEx.error().code() == null) {
            return false;
        }
        int code = mcpEx.error().code();
        return code == McpSchema.ErrorCodes.METHOD_NOT_FOUND
                || code == McpSchema.ErrorCodes.INVALID_REQUEST
                || code == McpSchema.ErrorCodes.INVALID_PARAMS
                || code == McpSchema.ErrorCodes.UNSUPPORTED_PROTOCOL_VERSION;
    }

    private static Boolean evaluateFallbackMessage(String message) {
        if (message == null) {
            return null;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("timeout")
                || lower.contains("timed out")
                || lower.contains("401")
                || lower.contains("403")
                || lower.contains("unauthorized")
                || lower.contains("forbidden")
                || lower.contains("redirect")) {
            return Boolean.FALSE;
        }
        if (lower.contains("method not found")
                || lower.contains("unsupported protocol version")
                || lower.contains("invalid request")) {
            return Boolean.TRUE;
        }
        return null;
    }

    static DiscoveredMcpTool convertTool(McpSchema.Tool tool) {
        if (tool == null || tool.name() == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        return convertValidatedTool(
                tool.name(),
                tool.description(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations() != null ? tool.annotations().destructiveHint() : null,
                tool.annotations() != null ? tool.annotations().readOnlyHint() : null);
    }

    static DiscoveredMcpTool convertValidatedTool(
            String remoteName,
            String rawDescription,
            Object rawInputSchema,
            Object rawOutputSchema,
            Boolean destructiveHint,
            Boolean readOnlyHint) {
        if (remoteName == null
                || remoteName.isEmpty()
                || remoteName.length() > McpModels.MAX_REMOTE_NAME_LENGTH
                || CommonUtils.containsControlChar(remoteName)) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        String cleanDesc = stripControlChars(rawDescription != null ? rawDescription : "");
        if (cleanDesc.length() > McpModels.MAX_TOOL_DESCRIPTION_LENGTH) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        Map<String, Object> inputSchema = validateAndConvertSchema(rawInputSchema, "mcp_discovery_tool_invalid", true);
        Map<String, Object> outputSchema = validateAndConvertSchema(
                rawOutputSchema, "mcp_discovery_output_schema_invalid", false);
        return new DiscoveredMcpTool(
                remoteName,
                cleanDesc,
                inputSchema,
                outputSchema,
                resolveSideEffectHints(destructiveHint, readOnlyHint));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> validateAndConvertSchema(
            Object rawSchema, String errorCode, boolean allowMissingType) {
        if (rawSchema == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, errorCode);
        }
        Map<String, Object> schemaMap;
        try {
            schemaMap = JSON_MAPPER.convertValue(rawSchema, Map.class);
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, errorCode);
        }
        Object type = schemaMap != null ? schemaMap.get("type") : null;
        if (schemaMap == null
                || (allowMissingType
                        ? (type != null && !"object".equals(type))
                        : !"object".equals(type))) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, errorCode);
        }
        validateSchemaBytes(schemaMap, errorCode);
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
        return resolveSideEffectHints(annotations.destructiveHint(), annotations.readOnlyHint());
    }

    static ToolSideEffectLevel resolveSideEffectHints(
            Boolean destructiveHint, Boolean readOnlyHint) {
        if (Boolean.TRUE.equals(destructiveHint)) {
            return ToolSideEffectLevel.WRITE;
        }
        if (Boolean.TRUE.equals(readOnlyHint)) {
            return ToolSideEffectLevel.READ_ONLY;
        }
        if (Boolean.FALSE.equals(readOnlyHint)) {
            return ToolSideEffectLevel.WRITE;
        }
        return ToolSideEffectLevel.UNKNOWN;
    }

    static void closeTransport(McpClientTransport transport) {
        if (transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // 关闭失败时继续释放底层资源
            }
        }
        closeJdkHttpClient(transport);
    }

    private static void closeJdkHttpClient(McpClientTransport transport) {
        if (!(transport instanceof HttpClientMcpTransport)) {
            return;
        }
        try {
            Field field = HttpClientMcpTransport.class.getDeclaredField("httpClient");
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

    private static void destroyProcess(Process process) {
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static Duration remainingTimeout(long deadlineNanos, boolean discovery) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new DomainException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
        }
        return Duration.ofNanos(remainingNanos);
    }

    private static <T> T awaitWithinDeadline(
            Mono<T> operation, long deadlineNanos, boolean discovery) {
        Duration remaining = remainingTimeout(deadlineNanos, discovery);
        com.athena.common.execution.ExecutionControl control = discovery
                ? com.athena.common.execution.ExecutionControl.NONE
                : McpAwaitSupport.currentControl();
        if (control != com.athena.common.execution.ExecutionControl.NONE) {
            return McpAwaitSupport.awaitWithControl(operation, remaining, control, discovery);
        }
        try {
            return operation.block(remaining);
        } catch (IllegalStateException e) {
            String msg = e.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("timeout")) {
                throw new DomainException(
                        HttpStatus.GATEWAY_TIMEOUT,
                        discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
            }
            throw e;
        }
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

    record ModernBuiltClient(McpAsyncClient client, McpClientTransport transport) {
    }

    static final class ProcessBoundModernStdioTransport
            implements McpClientTransport, AutoCloseable {
        private final StdioMcpClientTransport delegate;
        private final Process process;

        ProcessBoundModernStdioTransport(StdioMcpClientTransport delegate, Process process) {
            this.delegate = delegate;
            this.process = process;
        }

        @Override
        public Flux<JsonRpc.JSONRPCMessage> exchange(McpTransportRequest request) {
            return delegate.exchange(request);
        }

        boolean isProcessAlive() {
            return process.isAlive();
        }

        @Override
        public void close() {
            try {
                delegate.close();
            } finally {
                destroyProcess(process);
            }
        }
    }
}
