package com.athena.mcp.model;

import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.SecretPurpose;
import com.athena.mcp.enums.McpTransport;
import com.athena.security.crypto.SecretCipher;
import com.athena.tool.enums.ToolSideEffectLevel;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/**
 * MCP Server 请求/响应 DTO、连接配置校验与秘密合并规则。
 */
public final class McpModels {

    private McpModels() {}

    public static final String FUNCTION_NAME_PREFIX = "mcp__";
    public static final int MAX_NAME_LENGTH = 120;
    public static final int MAX_TOOL_DESCRIPTION_LENGTH = 8192;
    public static final int MAX_REMOTE_NAME_LENGTH = 256;
    public static final int MAX_TOOL_SCHEMA_BYTES = 256 * 1024;

    private static final Pattern SECRET_PLACEHOLDER_PATTERN =
            Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.-]*)\\}");

    private static final Set<String> RESERVED_HTTP_SECRET_NAMES =
            Set.of(
                    "host",
                    "content-length",
                    "connection",
                    "transfer-encoding",
                    "accept",
                    "content-type",
                    "mcp-protocol-version",
                    "mcp-method",
                    "mcp-name",
                    "mcp-session-id",
                    "last-event-id");

    private static final Set<String> CLOUD_METADATA_IPS =
            Set.of("169.254.169.254", "169.254.170.2", "100.100.100.200", "fd00:ec2::254");

    /**
     * 严格连接配置密封接口（按 JSONB 互斥键 url / command 无判别字段反序列化）。
     */
    @JsonDeserialize(using = McpServerConfigDeserializer.class)
    public sealed interface McpServerConfig permits StreamableHttpConfig, StdioConfig {
        McpTransport transport();

        SecretPurpose secretPurpose();
    }

    /**
     * Streamable HTTP 连接配置（仅允许 HTTPS，拒绝凭据、查询串、片段、控制字符与云元数据 IP）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StreamableHttpConfig(String url) implements McpServerConfig {
        public StreamableHttpConfig {
            validateHttpUrl(url);
        }

        @Override
        public McpTransport transport() {
            return McpTransport.STREAMABLE_HTTP;
        }

        @Override
        public SecretPurpose secretPurpose() {
            return SecretPurpose.HTTP_HEADERS;
        }
    }

    /**
     * Stdio 子进程连接配置（仅允许绝对路径 command、无 NUL 的 args 与可选绝对路径 cwd）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StdioConfig(String command, List<String> args, String cwd)
            implements McpServerConfig {
        public StdioConfig {
            if (command == null
                    || !command.startsWith("/")
                    || command.indexOf('\0') >= 0
                    || args == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            for (String arg : args) {
                if (arg == null || arg.indexOf('\0') >= 0) {
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
            }
            if (cwd != null && (!cwd.startsWith("/") || cwd.indexOf('\0') >= 0)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            args = List.copyOf(args);
        }

        @Override
        public McpTransport transport() {
            return McpTransport.STDIO;
        }

        @Override
        public SecretPurpose secretPurpose() {
            return SecretPurpose.STDIO_ENVIRONMENT;
        }
    }

    /**
     * McpServerConfig 多态反序列化器：根据 config_json 互斥键 url / command 区分具体实现并忽略未知历史字段。
     */
    static final class McpServerConfigDeserializer extends StdDeserializer<McpServerConfig> {

        McpServerConfigDeserializer() {
            super(McpServerConfig.class);
        }

        @Override
        public McpServerConfig deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException {
            JsonNode node = p.readValueAsTree();
            if (node == null || node.isNull()) {
                return null;
            }
            if (!node.isObject()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            boolean hasUrl = node.hasNonNull("url");
            boolean hasCommand = node.hasNonNull("command");
            if (hasUrl && hasCommand) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            if (hasUrl) {
                JsonNode urlNode = node.get("url");
                if (!urlNode.isTextual()) {
                    throw JsonMappingException.from(p, "mcp_config_invalid");
                }
                try {
                    return new StreamableHttpConfig(urlNode.textValue());
                } catch (DomainException e) {
                    throw JsonMappingException.from(p, e.getCode(), e);
                }
            }
            if (hasCommand) {
                JsonNode cmdNode = node.get("command");
                if (!cmdNode.isTextual()) {
                    throw JsonMappingException.from(p, "mcp_config_invalid");
                }
                List<String> args = new ArrayList<>();
                JsonNode argsNode = node.get("args");
                if (argsNode != null && !argsNode.isNull()) {
                    if (!argsNode.isArray()) {
                        throw JsonMappingException.from(p, "mcp_config_invalid");
                    }
                    for (JsonNode item : argsNode) {
                        if (!item.isTextual()) {
                            throw JsonMappingException.from(p, "mcp_config_invalid");
                        }
                        args.add(item.textValue());
                    }
                }
                JsonNode cwdNode = node.get("cwd");
                String cwd = null;
                if (cwdNode != null && !cwdNode.isNull()) {
                    if (!cwdNode.isTextual()) {
                        throw JsonMappingException.from(p, "mcp_config_invalid");
                    }
                    cwd = cwdNode.textValue();
                }
                try {
                    return new StdioConfig(cmdNode.textValue(), args, cwd);
                } catch (DomainException e) {
                    throw JsonMappingException.from(p, e.getCode(), e);
                }
            }
            throw JsonMappingException.from(p, "mcp_config_invalid");
        }
    }

    public record DiscoveredMcpTool(
            String remoteName,
            String description,
            Map<String, Object> inputSchema,
            ToolSideEffectLevel sideEffectLevel) {

        public DiscoveredMcpTool(
                String remoteName, String description, Map<String, Object> inputSchema) {
            this(remoteName, description, inputSchema, ToolSideEffectLevel.UNKNOWN);
        }
    }

    public record VisibilityGrantRequest(
            GrantTargetType targetType, String targetId, Boolean includeSubdepartments) {

        public VisibilityGrantInput toDomain() {
            if (targetType == null || targetId == null || targetId.isBlank()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            return new VisibilityGrantInput(
                    targetType, targetId, Boolean.TRUE.equals(includeSubdepartments));
        }
    }

    public record McpServerCreateRequest(
            String name,
            McpTransport transport,
            String url,
            String command,
            List<String> args,
            String cwd,
            Map<String, String> secrets,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantRequest> visibilityGrants) {

        public McpServerConfig toDomainConfig() {
            return buildConfig(transport, url, command, args, cwd);
        }

        public VisibilityScope parsedVisibilityScope() {
            return parseVisibilityScope(visibilityScope);
        }
    }

    public record McpServerUpdateRequest(
            Integer expectedConfigVersion,
            String name,
            McpTransport transport,
            String url,
            String command,
            List<String> args,
            String cwd,
            Map<String, String> secrets,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantRequest> visibilityGrants) {

        public McpServerConfig toDomainConfig() {
            return buildConfig(transport, url, command, args, cwd);
        }

        public VisibilityScope parsedVisibilityScope() {
            return parseVisibilityScope(visibilityScope);
        }
    }

    /**
     * 局部 PATCH 更新模型：使用 JsonNode 精确区分“未传字段”与“显式传 null”。
     */
    public record McpServerPatchRequest(
            Integer expectedConfigVersion,
            String name,
            Map<String, Object> config,
            Map<String, String> secretsUpsert,
            List<String> secretsRemove,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantInput> visibilityGrants,
            Boolean enabled,
            boolean rediscover,
            Set<String> changedFields) {

        private static final Set<String> MUTABLE_FIELDS = Set.of(
                "name", "config", "secrets_upsert", "secrets_remove", "visibility_scope",
                "owner_department_id", "visibility_grants", "enabled");

        public McpServerPatchRequest {
            changedFields = Set.copyOf(changedFields);
        }

        public static McpServerPatchRequest fromJsonNode(JsonNode body) {
            if (body == null || !body.isObject()) {
                throw invalidPatch();
            }
            Set<String> changedFields = new HashSet<>();
            body.fieldNames().forEachRemaining(changedFields::add);
            changedFields.remove("expected_config_version");
            changedFields.remove("rediscover");
            if (!MUTABLE_FIELDS.containsAll(changedFields)) {
                throw invalidPatch();
            }
            JsonNode version = body.path("expected_config_version");
            if (!version.isIntegralNumber() || version.asInt() < 1) {
                throw invalidPatch();
            }

            String scope = body.has("visibility_scope") ? readText(body.get("visibility_scope")) : null;
            return new McpServerPatchRequest(
                    version.asInt(),
                    body.has("name") ? readText(body.get("name")) : null,
                    body.has("config") ? jsonObjectToMap(requireObject(body.get("config"))) : null,
                    body.hasNonNull("secrets_upsert") ? readSecrets(body.get("secrets_upsert")) : null,
                    body.hasNonNull("secrets_remove") ? readNames(body.get("secrets_remove")) : null,
                    scope == null ? null : parseVisibilityScope(scope),
                    body.hasNonNull("owner_department_id") ? readText(body.get("owner_department_id")) : null,
                    body.hasNonNull("visibility_grants") ? readGrants(body.get("visibility_grants")) : null,
                    body.has("enabled") ? readBoolean(body.get("enabled")) : null,
                    body.has("rediscover") && readBoolean(body.get("rediscover")),
                    changedFields);
        }

        public boolean hasMutation() {
            return rediscover || !changedFields.isEmpty();
        }

        public boolean ownerDepartmentIdSet() {
            return changedFields.contains("owner_department_id");
        }

        public boolean visibilityGrantsSet() {
            return changedFields.contains("visibility_grants");
        }

        private static Map<String, String> readSecrets(JsonNode node) {
            Map<String, String> secrets = new LinkedHashMap<>();
            requireObject(node).properties().forEach(entry ->
                    secrets.put(entry.getKey(), readText(entry.getValue())));
            return secrets;
        }

        private static List<String> readNames(JsonNode node) {
            List<String> names = new ArrayList<>();
            for (JsonNode item : requireArray(node)) {
                names.add(readText(item));
            }
            return names;
        }

        private static List<VisibilityGrantInput> readGrants(JsonNode node) {
            List<VisibilityGrantInput> grants = new ArrayList<>();
            for (JsonNode item : requireArray(node)) {
                requireObject(item);
                String rawType = item.path("target_type").textValue();
                GrantTargetType targetType;
                try {
                    targetType = rawType != null ? GrantTargetType.fromValue(rawType) : null;
                } catch (IllegalArgumentException e) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                grants.add(new VisibilityGrantRequest(
                        targetType,
                        item.path("target_id").textValue(),
                        item.path("include_subdepartments").booleanValue()).toDomain());
            }
            return grants;
        }

        private static String readText(JsonNode node) {
            if (!node.isTextual()) {
                throw invalidPatch();
            }
            return node.textValue();
        }

        private static boolean readBoolean(JsonNode node) {
            if (!node.isBoolean()) {
                throw invalidPatch();
            }
            return node.booleanValue();
        }

        private static JsonNode requireObject(JsonNode node) {
            if (!node.isObject()) {
                throw invalidPatch();
            }
            return node;
        }

        private static JsonNode requireArray(JsonNode node) {
            if (!node.isArray()) {
                throw invalidPatch();
            }
            return node;
        }

        private static DomainException invalidPatch() {
            return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
    }

    public record McpServerEnabledRequest(Boolean enabled, Integer expectedConfigVersion) {}

    public record McpHttpConfigResponse(String url) {}

    public record McpStdioConfigResponse(String command, List<String> args, String cwd) {}

    public record McpSecretMetadataResponse(String name, boolean hasValue) {}

    public record McpServerResponse(
            String id,
            String name,
            McpTransport transport,
            Object config,
            List<McpSecretMetadataResponse> secrets,
            int configVersion,
            boolean enabled,
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrant> visibilityGrants,
            String createdBy,
            Instant createdAt,
            Instant updatedAt,
            Instant toolsDiscoveredAt) {}

    public record McpServerListResponse(
            List<McpServerResponse> items, long total, int page, int pageSize) {}

    // ---------------- 校验与转换辅助方法 ----------------

    public static McpServerConfig buildConfig(
            McpTransport transport, String url, String command, List<String> args, String cwd) {
        if (transport == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        if (transport == McpTransport.STREAMABLE_HTTP) {
            if (url == null || command != null || args != null || cwd != null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            return new StreamableHttpConfig(url);
        }
        if (command == null || url != null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        return new StdioConfig(command, args != null ? args : List.of(), cwd);
    }

    public static McpServerConfig buildConfig(
            String transportRaw, String url, String command, List<String> args, String cwd) {
        if (transportRaw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        McpTransport transport;
        try {
            transport = McpTransport.fromValue(transportRaw);
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        return buildConfig(transport, url, command, args, cwd);
    }

    public static VisibilityScope parseVisibilityScope(VisibilityScope scope) {
        if (scope == null) {
            return VisibilityScope.COMPANY;
        }
        if (scope == VisibilityScope.COMPANY || scope == VisibilityScope.DEPARTMENT) {
            return scope;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
    }



    public static VisibilityScope parseVisibilityScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return VisibilityScope.COMPANY;
        }
        if ("company".equals(raw)) {
            return VisibilityScope.COMPANY;
        }
        if ("department".equals(raw)) {
            return VisibilityScope.DEPARTMENT;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
    }

    public static String validateServerName(String rawName) {
        if (rawName == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_server_name_invalid");
        }
        String normalized = rawName.trim();
        if (normalized.isEmpty() || normalized.length() > MAX_NAME_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_server_name_invalid");
        }
        for (int i = 0; i < normalized.length(); i++) {
            if (normalized.charAt(i) < 32) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_server_name_invalid");
            }
        }
        return normalized;
    }

    public static Map<String, String> validateAndNormalizeSecrets(
            McpServerConfig config, Map<String, String> secrets) {
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        long totalBytes = 0;
        Set<String> lowerHttpKeys = new HashSet<>();
        for (Map.Entry<String, String> entry : safeSecrets.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (key == null
                    || val == null
                    || key.indexOf('\0') >= 0
                    || val.indexOf('\0') >= 0) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
            }
            if (config instanceof StreamableHttpConfig) {
                if (!isValidHttpSecretName(key)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_name_invalid");
                }
                if (!lowerHttpKeys.add(key.toLowerCase(Locale.ROOT))) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_name_invalid");
                }
                if (val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
                }
            } else {
                if (!isValidEnvironmentName(key)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_name_invalid");
                }
            }
            totalBytes += key.getBytes(StandardCharsets.UTF_8).length;
            totalBytes += val.getBytes(StandardCharsets.UTF_8).length;
        }
        if (totalBytes > SecretCipher.MAX_SECRET_BYTES) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
        }
        validateSecretPlaceholders(config, safeSecrets);
        return Collections.unmodifiableMap(new LinkedHashMap<>(safeSecrets));
    }

    public static void validateSecretPlaceholders(
            McpServerConfig config, Map<String, String> secrets) {
        Set<String> referenced = extractConfigSecretPlaceholders(config);
        if (referenced.isEmpty()) {
            return;
        }
        if (config instanceof StreamableHttpConfig) {
            Set<String> availableLower = new HashSet<>();
            for (String key : secrets.keySet()) {
                availableLower.add(key.toLowerCase(Locale.ROOT));
            }
            for (String ref : referenced) {
                if (!availableLower.contains(ref.toLowerCase(Locale.ROOT))) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_placeholder_missing");
                }
            }
        } else {
            for (String ref : referenced) {
                if (!secrets.containsKey(ref)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_placeholder_missing");
                }
            }
        }
    }

    public static Set<String> extractConfigSecretPlaceholders(McpServerConfig config) {
        List<String> texts = new ArrayList<>();
        if (config instanceof StreamableHttpConfig http) {
            texts.add(http.url());
        } else if (config instanceof StdioConfig stdio) {
            texts.add(stdio.command());
            texts.addAll(stdio.args());
            if (stdio.cwd() != null) {
                texts.add(stdio.cwd());
            }
        }
        Set<String> placeholders = new LinkedHashSet<>();
        for (String text : texts) {
            Matcher matcher = SECRET_PLACEHOLDER_PATTERN.matcher(text);
            while (matcher.find()) {
                placeholders.add(matcher.group(1));
            }
        }
        return placeholders;
    }

    public static McpServerConfig mergeServerConfig(
            McpServerConfig existing, Map<String, Object> patch) {
        if (patch == null || patch.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        if (existing instanceof StreamableHttpConfig) {
            Set<String> keys = patch.keySet();
            if (!Set.of("transport", "url").containsAll(keys) || !patch.containsKey("url")) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            if (patch.containsKey("transport")
                    && !"streamable_http".equals(patch.get("transport"))) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            Object url = patch.get("url");
            if (!(url instanceof String urlStr)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            return new StreamableHttpConfig(urlStr);
        }
        if (existing instanceof StdioConfig stdio) {
            Set<String> keys = patch.keySet();
            if (!Set.of("transport", "command", "args", "cwd").containsAll(keys)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            boolean hasField =
                    patch.containsKey("command")
                            || patch.containsKey("args")
                            || patch.containsKey("cwd");
            if (!hasField) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            if (patch.containsKey("transport") && !"stdio".equals(patch.get("transport"))) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
            String command = stdio.command();
            if (patch.containsKey("command")) {
                if (!(patch.get("command") instanceof String cmdStr)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
                command = cmdStr;
            }
            List<String> args = stdio.args();
            if (patch.containsKey("args")) {
                Object rawArgs = patch.get("args");
                if (!(rawArgs instanceof List<?> list)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
                List<String> nextArgs = new ArrayList<>(list.size());
                for (Object item : list) {
                    if (!(item instanceof String s)) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                    }
                    nextArgs.add(s);
                }
                args = nextArgs;
            }
            String cwd = stdio.cwd();
            if (patch.containsKey("cwd")) {
                Object rawCwd = patch.get("cwd");
                if (rawCwd != null && !(rawCwd instanceof String)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
                cwd = (String) rawCwd;
            }
            return new StdioConfig(command, args, cwd);
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
    }

    public static Map<String, String> mergeSecrets(
            Map<String, String> existingSecrets,
            McpTransport transport,
            Map<String, String> secretsUpsert,
            List<String> secretsRemove) {
        Map<String, String> upsertMap = new LinkedHashMap<>();
        if (secretsUpsert != null) {
            for (Map.Entry<String, String> e : secretsUpsert.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || e.getKey().isEmpty()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
                }
                upsertMap.put(e.getKey(), e.getValue());
            }
        }
        List<String> removeKeys = new ArrayList<>();
        if (secretsRemove != null) {
            for (String k : secretsRemove) {
                if (k == null || k.isEmpty() || k.indexOf('\0') >= 0) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
                }
                removeKeys.add(k);
            }
        }

        // 拒绝 upsert 与 remove 存在交集键（HTTP Header 额外做大小写不敏感交集检查）
        for (String rk : removeKeys) {
            if (upsertMap.containsKey(rk)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_overlap");
            }
        }
        if (transport == McpTransport.STREAMABLE_HTTP) {
            Set<String> upsertLower = new HashSet<>();
            for (String uk : upsertMap.keySet()) {
                upsertLower.add(uk.toLowerCase(Locale.ROOT));
            }
            for (String rk : removeKeys) {
                if (upsertLower.contains(rk.toLowerCase(Locale.ROOT))) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_overlap");
                }
            }
        }

        Map<String, String> merged = new LinkedHashMap<>(existingSecrets);
        if (transport == McpTransport.STREAMABLE_HTTP) {
            Set<String> removeLower = new HashSet<>();
            for (String rk : removeKeys) {
                removeLower.add(rk.toLowerCase(Locale.ROOT));
            }
            Set<String> upsertLower = new HashSet<>();
            for (String uk : upsertMap.keySet()) {
                upsertLower.add(uk.toLowerCase(Locale.ROOT));
            }
            var it = merged.keySet().iterator();
            while (it.hasNext()) {
                String oldKey = it.next();
                String oldLower = oldKey.toLowerCase(Locale.ROOT);
                if (removeKeys.contains(oldKey)
                        || removeLower.contains(oldLower)
                        || upsertLower.contains(oldLower)) {
                    it.remove();
                }
            }
        } else {
            for (String rk : removeKeys) {
                merged.remove(rk);
            }
        }
        merged.putAll(upsertMap);
        return merged;
    }

    private static void validateHttpUrl(String url) {
        if (url == null || url.isEmpty() || url.contains("?") || url.contains("#")) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        for (int i = 0; i < url.length(); i++) {
            char ch = url.charAt(i);
            if (ch < 32 || ch == 127) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            String authority = uri.getRawAuthority();
            int port = uri.getPort();
            if (scheme == null
                    || !"https".equalsIgnoreCase(scheme)
                    || host == null
                    || host.isEmpty()
                    || uri.getRawUserInfo() != null
                    || (authority != null && authority.contains("@"))
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || (port != -1 && (port < 1 || port > 65535))
                    || isCloudMetadataLiteral(host)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
            }
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
    }

    private static boolean isCloudMetadataLiteral(String rawHost) {
        String host = rawHost;
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int zoneIdx = host.indexOf('%');
        if (zoneIdx >= 0) {
            host = host.substring(0, zoneIdx);
        }
        if (CLOUD_METADATA_IPS.contains(host.toLowerCase(Locale.ROOT))) {
            return true;
        }
        // 仅当 host 本身是 IP 字面量时检查，避免触发 DNS 解析
        if (!isIpLiteral(host)) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(host);
            String normalized = addr.getHostAddress().toLowerCase(Locale.ROOT);
            if (CLOUD_METADATA_IPS.contains(normalized)) {
                return true;
            }
            if (addr instanceof Inet6Address inet6) {
                byte[] bytes = inet6.getAddress();
                // 检查 IPv4-mapped IPv6 ::ffff:a.b.c.d
                boolean isV4Mapped = true;
                for (int i = 0; i < 10; i++) {
                    if (bytes[i] != 0) {
                        isV4Mapped = false;
                        break;
                    }
                }
                if (isV4Mapped && bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff) {
                    String mappedV4 =
                            (bytes[12] & 0xff)
                                    + "."
                                    + (bytes[13] & 0xff)
                                    + "."
                                    + (bytes[14] & 0xff)
                                    + "."
                                    + (bytes[15] & 0xff);
                    return CLOUD_METADATA_IPS.contains(mappedV4);
                }
            }
        } catch (UnknownHostException ignored) {
            return false;
        }
        return false;
    }

    private static boolean isIpLiteral(String host) {
        if (host.contains(":")) {
            return true;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            for (int i = 0; i < p.length(); i++) {
                if (!Character.isDigit(p.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isValidHttpSecretName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (RESERVED_HTTP_SECRET_NAMES.contains(lower) || lower.startsWith("mcp-param-")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean ok =
                    (ch >= 'A' && ch <= 'Z')
                            || (ch >= 'a' && ch <= 'z')
                            || (ch >= '0' && ch <= '9')
                            || "!#$%&'*+-.^_`|~".indexOf(ch) >= 0;
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidEnvironmentName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        char first = name.charAt(0);
        if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || first == '_')) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean ok =
                    (ch >= 'A' && ch <= 'Z')
                            || (ch >= 'a' && ch <= 'z')
                            || (ch >= '0' && ch <= '9')
                            || ch == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> jsonObjectToMap(JsonNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        var fields = node.fields();
        while (fields.hasNext()) {
            var e = fields.next();
            map.put(e.getKey(), jsonNodeToJava(e.getValue()));
        }
        return map;
    }

    private static Object jsonNodeToJava(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                list.add(jsonNodeToJava(item));
            }
            return list;
        }
        if (node.isObject()) {
            return jsonObjectToMap(node);
        }
        return node.asText();
    }
}
