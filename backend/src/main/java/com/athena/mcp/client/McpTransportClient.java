package com.athena.mcp.client;

import com.athena.config.AthenaProperties;
import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import com.athena.mcp.model.McpModels;

/**
 * 受控 MCP 传输与发现/调用客户端（基于 OkHttp 的 Streamable HTTP / SSE 与 Stdio JSON-RPC 2.0）。
 */
@Component
public class McpTransportClient {

    public static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_DISCOVERY_PAGES = 100;
    public static final int MAX_DISCOVERED_TOOLS = 200;

    private static final String MCP_PROTOCOL_VERSION = "2025-03-26";
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final Set<String> allowedStdioBaseEnvNames;
    private final Map<String, String> stdioBaseEnvironment;
    private final OkHttpClient httpClient;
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
        // 强制禁用 HTTP/HTTPS 重定向，避免 3xx 跳转到内网/元数据端点绕过 SSRF 校验
        this.httpClient =
                (okHttpClient != null ? okHttpClient : new OkHttpClient())
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
        this.deadline = deadline != null ? deadline : DEFAULT_DEADLINE;
        this.maxResponseBytes = maxResponseBytes;
    }

    /**
     * 解析白名单环境变量名列表（逗号分隔）。
     */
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
            Set<String> allowedNames, Map<String, String> hostEnv) {
        if (allowedNames.isEmpty() || hostEnv == null || hostEnv.isEmpty()) {
            return Map.of();
        }
        Map<String, String> filtered = new LinkedHashMap<>();
        for (String name : allowedNames) {
            if (name.startsWith("ATHENA_")) {
                continue;
            }
            String value = hostEnv.get(name);
            if (value != null && value.indexOf('\0') < 0) {
                filtered.put(name, value);
            }
        }
        return Collections.unmodifiableMap(filtered);
    }

    /**
     * 构建 Stdio 子进程环境变量：白名单宿主变量 + 解密后的服务器 stdio_environment 凭据。
     */
    Map<String, String> buildStdioEnvironment(Map<String, String> serverSecrets) {
        Map<String, String> env = new LinkedHashMap<>(stdioBaseEnvironment);
        if (serverSecrets != null) {
            for (Map.Entry<String, String> entry : serverSecrets.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null
                        || k.isEmpty()
                        || k.contains("=")
                        || k.indexOf('\0') >= 0
                        || v == null
                        || v.indexOf('\0') >= 0) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_stdio_environment_invalid");
                }
                env.put(k, v);
            }
        }
        return Collections.unmodifiableMap(env);
    }

    /**
     * 在单一 deadline 内连接远端 MCP Server 并发现全部工具定义。
     */
    public List<DiscoveredMcpTool> discover(
            McpServerConfig config, Map<String, String> secrets) {
        if (config instanceof StreamableHttpConfig httpConfig) {
            return discoverViaHttp(httpConfig, secrets != null ? secrets : Map.of());
        }
        if (config instanceof StdioConfig stdioConfig) {
            return discoverViaStdio(stdioConfig, secrets != null ? secrets : Map.of());
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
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
        if (config instanceof StreamableHttpConfig httpConfig) {
            return callToolViaHttp(
                    httpConfig,
                    secrets != null ? secrets : Map.of(),
                    remoteName,
                    arguments != null ? arguments : Map.of(),
                    effectiveTimeout);
        }
        if (config instanceof StdioConfig stdioConfig) {
            return callToolViaStdio(
                    stdioConfig,
                    secrets != null ? secrets : Map.of(),
                    remoteName,
                    arguments != null ? arguments : Map.of(),
                    effectiveTimeout);
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
    }

    // ---------------- Streamable HTTP / SSE 实现 ----------------

    private List<DiscoveredMcpTool> discoverViaHttp(
            StreamableHttpConfig config, Map<String, String> headers) {
        long deadlineNanos = System.nanoTime() + deadline.toNanos();
        AtomicLong rpcIdSeq = new AtomicLong(1);
        HttpSessionContext session =
                initializeHttpSession(config.url(), headers, deadlineNanos, rpcIdSeq);
        return listAllHttpTools(config.url(), headers, session.sessionId(), deadlineNanos, rpcIdSeq);
    }

    private JsonNode callToolViaHttp(
            StreamableHttpConfig config,
            Map<String, String> headers,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout) {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        AtomicLong rpcIdSeq = new AtomicLong(1);
        HttpSessionContext session =
                initializeHttpSession(config.url(), headers, deadlineNanos, rpcIdSeq);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", remoteName);
        params.put("arguments", arguments);
        JsonNode response =
                sendHttpJsonRpc(
                        config.url(),
                        headers,
                        session.sessionId(),
                        buildJsonRpcRequest(rpcIdSeq, "tools/call", params),
                        deadlineNanos);
        return extractJsonRpcResult(response);
    }

    private record HttpSessionContext(String sessionId) {}

    private HttpSessionContext initializeHttpSession(
            String url, Map<String, String> headers, long deadlineNanos, AtomicLong rpcIdSeq) {
        Map<String, Object> initParams = new LinkedHashMap<>();
        initParams.put("protocolVersion", MCP_PROTOCOL_VERSION);
        initParams.put("capabilities", Map.of());
        initParams.put("clientInfo", Map.of("name", "athena", "version", "2.0.0"));

        HttpRpcOutcome initOutcome =
                postHttpRpc(
                        url,
                        headers,
                        null,
                        buildJsonRpcRequest(rpcIdSeq, "initialize", initParams),
                        deadlineNanos,
                        true);
        JsonNode result = extractJsonRpcResult(initOutcome.body());
        JsonNode capabilities = result.get("capabilities");
        if (capabilities == null || capabilities.isNull() || !capabilities.has("tools")
                || capabilities.get("tools").isNull()) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_tools_capability_missing");
        }

        // 发送 notifications/initialized，忽略 202/204 空响应
        postHttpRpc(
                url,
                headers,
                initOutcome.sessionId(),
                buildJsonRpcNotification("notifications/initialized", Map.of()),
                deadlineNanos,
                false);
        return new HttpSessionContext(initOutcome.sessionId());
    }

    private List<DiscoveredMcpTool> listAllHttpTools(
            String url,
            Map<String, String> headers,
            String sessionId,
            long deadlineNanos,
            AtomicLong rpcIdSeq) {
        String cursor = null;
        Set<String> seenCursors = new HashSet<>();
        List<DiscoveredMcpTool> discovered = new ArrayList<>();
        for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
            Map<String, Object> params =
                    cursor != null ? Map.of("cursor", cursor) : Map.of();
            JsonNode rpcResp =
                    sendHttpJsonRpc(
                            url,
                            headers,
                            sessionId,
                            buildJsonRpcRequest(rpcIdSeq, "tools/list", params),
                            deadlineNanos);
            JsonNode result = extractJsonRpcResult(rpcResp);
            String nextCursor = parseToolsPage(result, discovered);
            if (nextCursor == null) {
                return List.copyOf(discovered);
            }
            if (!seenCursors.add(nextCursor)) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_cursor_loop");
            }
            cursor = nextCursor;
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_page_limit");
    }

    private JsonNode sendHttpJsonRpc(
            String url,
            Map<String, String> headers,
            String sessionId,
            Map<String, Object> payload,
            long deadlineNanos) {
        return postHttpRpc(url, headers, sessionId, payload, deadlineNanos, true).body();
    }

    private record HttpRpcOutcome(JsonNode body, String sessionId) {}

    private HttpRpcOutcome postHttpRpc(
            String url,
            Map<String, String> headers,
            String sessionId,
            Map<String, Object> payload,
            long deadlineNanos,
            boolean expectJsonRpcResponse) {
        Duration remaining = remainingDuration(deadlineNanos);
        // OkHttp 要求非零超时至少为 1ms，避免剩余不足 1ms 时抛出 IllegalArgumentException
        Duration safeRemaining = remaining.toMillis() < 1L ? Duration.ofMillis(1) : remaining;
        try {
            String jsonBody = JSON_MAPPER.writeValueAsString(payload);
            Request.Builder reqBuilder =
                    new Request.Builder()
                            .url(url)
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json, text/event-stream")
                            .header("MCP-Protocol-Version", MCP_PROTOCOL_VERSION)
                            .post(
                                    RequestBody.create(
                                            jsonBody.getBytes(StandardCharsets.UTF_8),
                                            HttpClientConfig.JSON_MEDIA_TYPE));
            if (sessionId != null && !sessionId.isBlank()) {
                reqBuilder.header("Mcp-Session-Id", sessionId);
            }
            for (Map.Entry<String, String> h : headers.entrySet()) {
                reqBuilder.header(h.getKey(), h.getValue());
            }

            OkHttpClient callClient =
                    httpClient
                            .newBuilder()
                            .callTimeout(safeRemaining)
                            .readTimeout(safeRemaining)
                            .build();

            try (Response response = callClient.newCall(reqBuilder.build()).execute()) {
                int status = response.code();
                if (status >= 300 && status < 400) {
                    throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
                }
                if (status == 401 || status == 403) {
                    throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
                }
                if (status < 200 || status >= 300) {
                    throw new DomainException(
                            HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
                }

                String rawSessionId = response.header("Mcp-Session-Id");
                String nextSessionId =
                        (rawSessionId != null && !rawSessionId.isBlank())
                                ? rawSessionId
                                : sessionId;
                String rawContentType = response.header("Content-Type");
                String contentType =
                        (rawContentType != null && !rawContentType.isBlank()
                                        ? rawContentType
                                        : "application/json")
                                .toLowerCase(Locale.ROOT);

                ResponseBody responseBody = response.body();
                if (contentType.contains("text/event-stream")) {
                    if (!expectJsonRpcResponse
                            && (responseBody == null
                                    || responseBody.contentLength() == 0
                                    || responseBody.source().exhausted())) {
                        return new HttpRpcOutcome(null, nextSessionId);
                    }
                    if (responseBody == null) {
                        throw new DomainException(
                                HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
                    }
                    // 流式逐行解析 SSE 并在读取首个 JSON-RPC 后立即关闭响应体断流，严禁等 EOF
                    JsonNode parsed =
                            readFirstSseJsonRpc(responseBody.source(), maxResponseBytes);
                    return new HttpRpcOutcome(parsed, nextSessionId);
                }

                byte[] bodyBytes =
                        responseBody != null
                                ? readBoundedBytes(responseBody.source(), maxResponseBytes)
                                : new byte[0];
                if (!expectJsonRpcResponse && bodyBytes.length == 0) {
                    return new HttpRpcOutcome(null, nextSessionId);
                }
                JsonNode parsed = JSON_MAPPER.readTree(bodyBytes);
                return new HttpRpcOutcome(parsed, nextSessionId);
            }
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
            }
            if (HttpClientConfig.isTimeoutException(e)) {
                throw new DomainException(HttpStatus.GATEWAY_TIMEOUT, "mcp_discovery_timeout");
            }
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        }
    }

    /**
     * 有界读取普通 HTTP 响应体字节，最多读 maxResponseBytes + 1 字节防止大响应耗尽内存。
     */
    static byte[] readBoundedBytes(BufferedSource source, int maxResponseBytes) throws IOException {
        Buffer out = new Buffer();
        long total = 0L;
        while (!source.exhausted()) {
            long toRead = Math.min(8192L, (long) maxResponseBytes + 1L - total);
            long read = source.read(out, toRead);
            if (read == -1L) {
                break;
            }
            total += read;
            if (total > maxResponseBytes) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
        }
        return out.readByteArray();
    }

    /**
     * 基于 Okio indexOf 按行流式读取 SSE 响应并提取首个有效 JSON-RPC data 事件，总读取字节受 maxResponseBytes 严格限制。
     */
    static JsonNode readFirstSseJsonRpc(BufferedSource source, int maxResponseBytes)
            throws IOException {
        if (source == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        }
        StringBuilder dataBuffer = new StringBuilder();
        long totalBytes = 0L;

        while (!source.exhausted()) {
            long remaining = (long) maxResponseBytes - totalBytes;
            if (remaining <= 0L) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
            long nlIndex = source.indexOf((byte) '\n', 0L, remaining + 1L);
            if (nlIndex >= 0L) {
                long lineBytes = nlIndex + 1L;
                if (lineBytes > remaining) {
                    throw new DomainException(
                            HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
                }
                String line = source.readUtf8(nlIndex);
                source.skip(1L);
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                totalBytes += lineBytes;
                JsonNode parsed = processSseLine(line, dataBuffer);
                if (parsed != null) {
                    // 收到首个完整 JSON-RPC 事件后立即返回，由上层 try-with-resources 关闭连接断流
                    return parsed;
                }
            } else {
                // 未命中换行时可能是单行超限或已达 EOF
                if (source.getBuffer().size() > remaining) {
                    throw new DomainException(
                            HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
                }
                String lastLine = source.readUtf8();
                if (lastLine.endsWith("\r")) {
                    lastLine = lastLine.substring(0, lastLine.length() - 1);
                }
                JsonNode parsed = processSseLine(lastLine, dataBuffer);
                if (parsed != null) {
                    return parsed;
                }
                break;
            }
        }

        if (!dataBuffer.isEmpty()) {
            String raw = dataBuffer.toString().trim();
            if (!raw.isEmpty() && !"[DONE]".equals(raw)) {
                return JSON_MAPPER.readTree(raw);
            }
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
    }

    private static JsonNode processSseLine(String line, StringBuilder dataBuffer)
            throws IOException {
        if (line.isEmpty()) {
            if (!dataBuffer.isEmpty()) {
                String raw = dataBuffer.toString().trim();
                dataBuffer.setLength(0);
                if (!raw.isEmpty() && !"[DONE]".equals(raw)) {
                    return JSON_MAPPER.readTree(raw);
                }
            }
            return null;
        }
        if (line.startsWith("data:")) {
            String dataPart = line.substring("data:".length()).trim();
            if (!dataBuffer.isEmpty()) {
                dataBuffer.append('\n');
            }
            dataBuffer.append(dataPart);
        }
        return null;
    }

    // ---------------- Stdio 子进程实现 ----------------

    private List<DiscoveredMcpTool> discoverViaStdio(
            StdioConfig config, Map<String, String> secrets) {
        long deadlineNanos = System.nanoTime() + deadline.toNanos();
        AtomicLong rpcIdSeq = new AtomicLong(1);
        Process process = startStdioProcess(config, secrets);
        BufferedWriter writer = null;
        BufferedReader reader = null;
        try {
            writer =
                    new BufferedWriter(
                            new OutputStreamWriter(
                                    process.getOutputStream(), StandardCharsets.UTF_8));
            reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    process.getInputStream(), StandardCharsets.UTF_8));
            initializeStdioSession(writer, reader, deadlineNanos, rpcIdSeq);
            return listAllStdioTools(writer, reader, deadlineNanos, rpcIdSeq);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        } finally {
            // 先销毁子进程关闭管道，避免 readLine() 阻塞锁与 reader.close() 死锁
            destroyProcessSafely(process);
            closeQuietly(writer);
            closeQuietly(reader);
        }
    }

    private JsonNode callToolViaStdio(
            StdioConfig config,
            Map<String, String> secrets,
            String remoteName,
            Map<String, Object> arguments,
            Duration timeout) {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        AtomicLong rpcIdSeq = new AtomicLong(1);
        Process process = startStdioProcess(config, secrets);
        BufferedWriter writer = null;
        BufferedReader reader = null;
        try {
            writer =
                    new BufferedWriter(
                            new OutputStreamWriter(
                                    process.getOutputStream(), StandardCharsets.UTF_8));
            reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    process.getInputStream(), StandardCharsets.UTF_8));
            initializeStdioSession(writer, reader, deadlineNanos, rpcIdSeq);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("name", remoteName);
            params.put("arguments", arguments);
            long reqId = rpcIdSeq.getAndIncrement();
            writeStdioMessage(writer, buildJsonRpcRequestWithId(reqId, "tools/call", params));
            JsonNode response = readStdioResponseForId(reader, reqId, deadlineNanos);
            return extractJsonRpcResult(response);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        } finally {
            // 先销毁子进程关闭管道，避免 readLine() 阻塞锁与 reader.close() 死锁
            destroyProcessSafely(process);
            closeQuietly(writer);
            closeQuietly(reader);
        }
    }

    private Process startStdioProcess(StdioConfig config, Map<String, String> secrets) {
        Path executable = Path.of(config.command());
        if (!executable.isAbsolute()
                || !Files.isRegularFile(executable)
                || !Files.isExecutable(executable)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_stdio_command_invalid");
        }
        if (config.cwd() != null) {
            Path cwdPath = Path.of(config.cwd());
            if (!cwdPath.isAbsolute() || !Files.isDirectory(cwdPath)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_stdio_cwd_invalid");
            }
        }
        Map<String, String> env = buildStdioEnvironment(secrets);
        List<String> commandLine = new ArrayList<>(1 + config.args().size());
        commandLine.add(config.command());
        commandLine.addAll(config.args());

        ProcessBuilder pb = new ProcessBuilder(commandLine);
        if (config.cwd() != null) {
            pb.directory(Path.of(config.cwd()).toFile());
        }
        // 严禁继承宿主进程环境变量，清空后仅注入白名单基础变量 + 服务器凭据
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        try {
            return pb.start();
        } catch (IOException e) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        }
    }

    private void initializeStdioSession(
            BufferedWriter writer,
            BufferedReader reader,
            long deadlineNanos,
            AtomicLong rpcIdSeq) throws IOException {
        Map<String, Object> initParams = new LinkedHashMap<>();
        initParams.put("protocolVersion", MCP_PROTOCOL_VERSION);
        initParams.put("capabilities", Map.of());
        initParams.put("clientInfo", Map.of("name", "athena", "version", "2.0.0"));

        long initId = rpcIdSeq.getAndIncrement();
        writeStdioMessage(writer, buildJsonRpcRequestWithId(initId, "initialize", initParams));
        JsonNode initResp = readStdioResponseForId(reader, initId, deadlineNanos);
        JsonNode result = extractJsonRpcResult(initResp);
        JsonNode capabilities = result.get("capabilities");
        if (capabilities == null
                || capabilities.isNull()
                || !capabilities.has("tools")
                || capabilities.get("tools").isNull()) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "mcp_tools_capability_missing");
        }
        writeStdioMessage(
                writer, buildJsonRpcNotification("notifications/initialized", Map.of()));
    }

    private List<DiscoveredMcpTool> listAllStdioTools(
            BufferedWriter writer,
            BufferedReader reader,
            long deadlineNanos,
            AtomicLong rpcIdSeq) throws IOException {
        String cursor = null;
        Set<String> seenCursors = new HashSet<>();
        List<DiscoveredMcpTool> discovered = new ArrayList<>();
        for (int page = 0; page < MAX_DISCOVERY_PAGES; page++) {
            Map<String, Object> params =
                    cursor != null ? Map.of("cursor", cursor) : Map.of();
            long reqId = rpcIdSeq.getAndIncrement();
            writeStdioMessage(writer, buildJsonRpcRequestWithId(reqId, "tools/list", params));
            JsonNode rpcResp = readStdioResponseForId(reader, reqId, deadlineNanos);
            JsonNode result = extractJsonRpcResult(rpcResp);
            String nextCursor = parseToolsPage(result, discovered);
            if (nextCursor == null) {
                return List.copyOf(discovered);
            }
            if (!seenCursors.add(nextCursor)) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_cursor_loop");
            }
            cursor = nextCursor;
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_page_limit");
    }

    private static void writeStdioMessage(BufferedWriter writer, Map<String, Object> message)
            throws IOException {
        String line = JSON_MAPPER.writeValueAsString(message);
        writer.write(line);
        writer.newLine();
        writer.flush();
    }

    private JsonNode readStdioResponseForId(
            BufferedReader reader, long expectedId, long deadlineNanos) {
        while (true) {
            Duration remaining = remainingDuration(deadlineNanos);
            CompletableFuture<String> lineFuture =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return reader.readLine();
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
            String line;
            try {
                line = lineFuture.get(remaining.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                lineFuture.cancel(true);
                throw new DomainException(HttpStatus.GATEWAY_TIMEOUT, "mcp_discovery_timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
            } catch (ExecutionException e) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
            }

            if (line == null) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
            }
            if (line.isBlank()) {
                continue;
            }
            if (line.getBytes(StandardCharsets.UTF_8).length > maxResponseBytes) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
            try {
                JsonNode node = JSON_MAPPER.readTree(line);
                JsonNode idNode = node.get("id");
                if (idNode != null && idNode.isIntegralNumber() && idNode.asLong() == expectedId) {
                    return node;
                }
                // 跳过服务端主动推送的 notification，继续等待匹配 id 的响应
            } catch (IOException e) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
            }
        }
    }

    private static void destroyProcessSafely(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.destroy();
            if (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(500, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 管道已随子进程销毁关闭，忽略关闭异常
        }
    }

    // ---------------- JSON-RPC 公共解析与工具校验 ----------------

    private static Map<String, Object> buildJsonRpcRequest(
            AtomicLong rpcIdSeq, String method, Map<String, Object> params) {
        return buildJsonRpcRequestWithId(rpcIdSeq.getAndIncrement(), method, params);
    }

    private static Map<String, Object> buildJsonRpcRequestWithId(
            long id, String method, Map<String, Object> params) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.put("params", params);
        return req;
    }

    private static Map<String, Object> buildJsonRpcNotification(
            String method, Map<String, Object> params) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("method", method);
        req.put("params", params);
        return req;
    }

    static JsonNode extractJsonRpcResult(JsonNode rpcResponse) {
        if (rpcResponse == null || !rpcResponse.isObject()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        }
        if (rpcResponse.has("error") && !rpcResponse.get("error").isNull()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_protocol_failed");
        }
        JsonNode result = rpcResponse.get("result");
        if (result == null || !result.isObject()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
        }
        return result;
    }

    static String parseToolsPage(JsonNode result, List<DiscoveredMcpTool> collector) {
        JsonNode toolsNode = result.get("tools");
        if (toolsNode == null || !toolsNode.isArray()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
        }
        JsonNode nextCursorNode = result.get("nextCursor");
        String nextCursor = null;
        if (nextCursorNode != null && !nextCursorNode.isNull()) {
            if (!nextCursorNode.isTextual() || nextCursorNode.asText().isEmpty()) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "mcp_discovery_result_invalid");
            }
            nextCursor = nextCursorNode.asText();
        }
        if (collector.size() + toolsNode.size() > MAX_DISCOVERED_TOOLS) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_limit");
        }
        for (JsonNode toolNode : toolsNode) {
            collector.add(convertToolNode(toolNode));
        }
        return nextCursor;
    }

    static DiscoveredMcpTool convertToolNode(JsonNode toolNode) {
        if (toolNode == null || !toolNode.isObject()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        JsonNode nameNode = toolNode.get("name");
        if (nameNode == null || !nameNode.isTextual()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        String remoteName = nameNode.asText();
        if (remoteName.isEmpty()
                || remoteName.length() > McpModels.MAX_REMOTE_NAME_LENGTH
                || containsControlChar(remoteName)) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }

        JsonNode descNode = toolNode.get("description");
        String rawDesc = "";
        if (descNode != null && !descNode.isNull()) {
            if (!descNode.isTextual()) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
            }
            rawDesc = descNode.asText();
        }
        String cleanDesc = stripControlChars(rawDesc);
        if (cleanDesc.length() > McpModels.MAX_TOOL_DESCRIPTION_LENGTH) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }

        JsonNode schemaNode = toolNode.get("inputSchema");
        if (schemaNode == null || !schemaNode.isObject()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "mcp_discovery_tool_invalid");
        }
        Map<String, Object> schemaMap =
                JSON_MAPPER.convertValue(schemaNode, new TypeReference<>() {});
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
        return new DiscoveredMcpTool(remoteName, cleanDesc, schemaMap);
    }

    private static Duration remainingDuration(long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new DomainException(HttpStatus.GATEWAY_TIMEOUT, "mcp_discovery_timeout");
        }
        return Duration.ofNanos(remainingNanos);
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
