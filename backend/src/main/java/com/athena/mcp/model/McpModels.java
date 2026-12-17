package com.athena.mcp.model;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.common.StrictJsonNodes;
import com.athena.common.enums.SecretPurpose;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * MCP Server 请求/响应 DTO、连接配置密封类型与工具目录投影模型。
 */
public final class McpModels {

    private McpModels() {
    }

    public static final String FUNCTION_NAME_PREFIX = "mcp__";
    public static final int MAX_NAME_LENGTH = 120;
    public static final int MAX_TOOL_DESCRIPTION_LENGTH = 8192;
    public static final int MAX_REMOTE_NAME_LENGTH = 256;
    public static final int MAX_TOOL_SCHEMA_BYTES = 256 * 1024;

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
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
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
            boolean hasUrl = node.isObject() && node.hasNonNull("url");
            boolean hasCommand = node.isObject() && node.hasNonNull("command");
            if (hasUrl == hasCommand) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            try {
                if (hasUrl) {
                    return new StreamableHttpConfig(requireText(p, node.get("url")));
                }
                return new StdioConfig(
                        requireText(p, node.get("command")),
                        readStdioArgs(p, node.get("args")),
                        optionalText(p, node.get("cwd")));
            } catch (DomainException e) {
                throw JsonMappingException.from(p, e.getCode(), e);
            }
        }

        private static String requireText(JsonParser p, JsonNode value) throws JsonMappingException {
            if (!value.isTextual()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            return value.textValue();
        }

        private static String optionalText(JsonParser p, JsonNode value) throws JsonMappingException {
            if (value == null || value.isNull()) {
                return null;
            }
            return requireText(p, value);
        }

        private static List<String> readStdioArgs(JsonParser p, JsonNode argsNode)
                throws JsonMappingException {
            if (argsNode == null || argsNode.isNull()) {
                return List.of();
            }
            if (!argsNode.isArray()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            List<String> args = new ArrayList<>(argsNode.size());
            for (JsonNode item : argsNode) {
                args.add(requireText(p, item));
            }
            return args;
        }
    }

    public record DiscoveredMcpTool(
            String remoteName,
            String description,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            ToolSideEffectLevel sideEffectLevel) {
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
                "name",
                "config",
                "secrets_upsert",
                "secrets_remove",
                "visibility_scope",
                "owner_department_id",
                "visibility_grants",
                "enabled");

        public McpServerPatchRequest {
            changedFields = Set.copyOf(changedFields);
        }

        private static final String INVALID_CODE = "mcp_request_invalid";

        public static McpServerPatchRequest fromJsonNode(JsonNode body) {
            StrictJsonNodes.requireObject(body, INVALID_CODE);
            Set<String> changedFields = extractChangedFields(body);
            int expectedVersion = StrictJsonNodes.requireInt(body.get("expected_config_version"), INVALID_CODE);
            if (expectedVersion < 1) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_CODE);
            }
            String scope = body.has("visibility_scope")
                    ? StrictJsonNodes.requireText(body.get("visibility_scope"), INVALID_CODE)
                    : null;
            return new McpServerPatchRequest(
                    expectedVersion,
                    body.has("name") ? StrictJsonNodes.requireText(body.get("name"), INVALID_CODE) : null,
                    body.has("config")
                            ? jsonObjectToMap(
                                    StrictJsonNodes.requireObject(body.get("config"), INVALID_CODE))
                            : null,
                    body.hasNonNull("secrets_upsert")
                            ? StrictJsonNodes.readStringMap(body.get("secrets_upsert"), INVALID_CODE)
                            : null,
                    body.hasNonNull("secrets_remove")
                            ? StrictJsonNodes.readStringList(body.get("secrets_remove"), INVALID_CODE)
                            : null,
                    scope == null ? null : parseVisibilityScope(scope),
                    body.hasNonNull("owner_department_id")
                            ? StrictJsonNodes.requireText(body.get("owner_department_id"), INVALID_CODE)
                            : null,
                    body.hasNonNull("visibility_grants")
                            ? readGrants(body.get("visibility_grants"))
                            : null,
                    body.has("enabled")
                            ? StrictJsonNodes.requireBoolean(body.get("enabled"), INVALID_CODE)
                            : null,
                    body.has("rediscover")
                            && StrictJsonNodes.requireBoolean(body.get("rediscover"), INVALID_CODE),
                    changedFields);
        }

        private static Set<String> extractChangedFields(JsonNode body) {
            Set<String> changedFields = new HashSet<>();
            body.fieldNames().forEachRemaining(changedFields::add);
            changedFields.remove("expected_config_version");
            changedFields.remove("rediscover");
            if (!MUTABLE_FIELDS.containsAll(changedFields)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_CODE);
            }
            return changedFields;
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

        private static List<VisibilityGrantInput> readGrants(JsonNode node) {
            List<VisibilityGrantInput> grants = new ArrayList<>();
            for (JsonNode item : StrictJsonNodes.requireArray(node, INVALID_CODE)) {
                StrictJsonNodes.requireObject(item, INVALID_CODE);
                String rawType = item.path("target_type").textValue();
                GrantTargetType targetType;
                try {
                    targetType = rawType != null ? GrantTargetType.fromValue(rawType) : null;
                } catch (IllegalArgumentException e) {
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_CODE);
                }
                grants.add(
                        new VisibilityGrantRequest(
                                targetType,
                                item.path("target_id").textValue(),
                                item.path("include_subdepartments").booleanValue())
                                .toDomain());
            }
            return grants;
        }
    }

    public record McpServerEnabledRequest(Boolean enabled, Integer expectedConfigVersion) {
    }

    public record McpHttpConfigResponse(String url) {
    }

    public record McpStdioConfigResponse(String command, List<String> args, String cwd) {
    }

    public record McpSecretMetadataResponse(String name, boolean hasValue) {
    }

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
            Instant toolsDiscoveredAt) {
    }

    public record McpServerListResponse(
            List<McpServerResponse> items, long total, int page, int pageSize) {
    }

    /**
     * MCP Server 名下工具来源投影（与管理端工具目录 JSON 契约保持完全一致）。
     */
    public record McpServerToolResponse(
            String toolId,
            String functionName,
            String description,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            String serverId,
            String remoteName,
            boolean requiresApproval,
            ToolSideEffectLevel sideEffectLevel,
            String displayName,
            String approvalSummaryTemplate,
            String resultSummaryTemplate,
            Map<String, String> parameterLabels,
            Map<String, String> resultLabels) {
    }

    public record McpServerToolListResponse(
            List<McpServerToolResponse> items, long total, int page, int pageSize) {
    }

    public static McpServerToolResponse toServerToolResponse(McpToolEntity row) {
        return new McpServerToolResponse(
                row.getId(),
                row.getFunctionName(),
                row.getDescription() != null ? row.getDescription() : "",
                row.getInputSchema() != null ? row.getInputSchema() : Map.of(),
                row.getOutputSchema() != null ? row.getOutputSchema() : Map.of(),
                row.getServerId(),
                row.getRemoteName(),
                Boolean.TRUE.equals(row.getRequiresApproval()),
                normalizeSideEffectLevel(row.getSideEffectLevel()),
                row.getDisplayName(),
                row.getApprovalSummaryTemplate(),
                row.getResultSummaryTemplate(),
                safeStringMap(row.getParameterLabels()),
                safeStringMap(row.getResultLabels()));
    }

    public static ToolSideEffectLevel normalizeSideEffectLevel(ToolSideEffectLevel level) {
        return level != null ? level : ToolSideEffectLevel.UNKNOWN;
    }

    private static Map<String, String> safeStringMap(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(raw));
    }

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final Pattern SECRET_PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.-]*)\\}");
    private static final Pattern HTTP_TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9!#$%&'*+\\-.^_`|~]+");
    private static final Pattern ENV_NAME_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private static final Set<String> RESERVED_HTTP_SECRET_NAMES = Set.of(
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

    private static final Set<String> CLOUD_METADATA_IPS = Set.of("169.254.169.254", "169.254.170.2", "100.100.100.200",
            "fd00:ec2::254");

    public static McpServerConfig buildConfig(
            McpTransport transport, String url, String command, List<String> args, String cwd) {
        if (transport == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        if (transport == McpTransport.STREAMABLE_HTTP) {
            if (url == null || command != null || args != null || cwd != null) {
                throw invalidConfig();
            }
            return new StreamableHttpConfig(url);
        }
        if (command == null || url != null) {
            throw invalidConfig();
        }
        return new StdioConfig(command, args != null ? args : List.of(), cwd);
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
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_server_name_invalid");
        }
        String normalized = rawName.trim();
        if (normalized.isEmpty() || normalized.length() > MAX_NAME_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_server_name_invalid");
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
        boolean isHttp = config instanceof StreamableHttpConfig;
        for (Map.Entry<String, String> entry : safeSecrets.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            validateSecretEntry(key, val, isHttp, lowerHttpKeys);
            totalBytes += key.getBytes(StandardCharsets.UTF_8).length;
            totalBytes += val.getBytes(StandardCharsets.UTF_8).length;
        }
        if (totalBytes > SecretCipher.MAX_SECRET_BYTES) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
        }
        validateSecretPlaceholders(config, safeSecrets);
        return Collections.unmodifiableMap(new LinkedHashMap<>(safeSecrets));
    }

    private static void validateSecretEntry(
            String key, String val, boolean isHttp, Set<String> lowerHttpKeys) {
        if (key == null || val == null || key.indexOf('\0') >= 0 || val.indexOf('\0') >= 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
        }
        if (isHttp) {
            if (!isValidHttpSecretName(key)
                    || !lowerHttpKeys.add(key.toLowerCase(Locale.ROOT))) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_name_invalid");
            }
            if (val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
            }
            return;
        }
        if (!isValidEnvironmentName(key)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_name_invalid");
        }
    }

    static void validateSecretPlaceholders(McpServerConfig config, Map<String, String> secrets) {
        Set<String> referenced = extractConfigSecretPlaceholders(config);
        if (referenced.isEmpty()) {
            return;
        }
        if (config instanceof StreamableHttpConfig) {
            Set<String> availableLower = toLowerSet(secrets.keySet());
            for (String ref : referenced) {
                if (!availableLower.contains(ref.toLowerCase(Locale.ROOT))) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_placeholder_missing");
                }
            }
            return;
        }
        for (String ref : referenced) {
            if (!secrets.containsKey(ref)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_placeholder_missing");
            }
        }
    }

    static Set<String> extractConfigSecretPlaceholders(McpServerConfig config) {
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
            throw invalidConfig();
        }
        if (existing instanceof StreamableHttpConfig) {
            return mergeHttpConfig(patch);
        }
        if (existing instanceof StdioConfig stdio) {
            return mergeStdioConfig(stdio, patch);
        }
        throw invalidConfig();
    }

    private static StreamableHttpConfig mergeHttpConfig(Map<String, Object> patch) {
        if (!Set.of("transport", "url").containsAll(patch.keySet()) || !patch.containsKey("url")) {
            throw invalidConfig();
        }
        if (patch.containsKey("transport") && !"streamable_http".equals(patch.get("transport"))) {
            throw invalidConfig();
        }
        if (!(patch.get("url") instanceof String urlStr)) {
            throw invalidConfig();
        }
        return new StreamableHttpConfig(urlStr);
    }

    private static StdioConfig mergeStdioConfig(StdioConfig stdio, Map<String, Object> patch) {
        if (!Set.of("transport", "command", "args", "cwd").containsAll(patch.keySet())) {
            throw invalidConfig();
        }
        boolean hasField = patch.containsKey("command")
                || patch.containsKey("args")
                || patch.containsKey("cwd");
        if (!hasField) {
            throw invalidConfig();
        }
        if (patch.containsKey("transport") && !"stdio".equals(patch.get("transport"))) {
            throw invalidConfig();
        }
        String command = readPatchedCommand(stdio.command(), patch);
        List<String> args = readPatchedArgs(stdio.args(), patch);
        String cwd = readPatchedCwd(stdio.cwd(), patch);
        return new StdioConfig(command, args, cwd);
    }

    private static String readPatchedCommand(String current, Map<String, Object> patch) {
        if (!patch.containsKey("command")) {
            return current;
        }
        if (!(patch.get("command") instanceof String cmdStr)) {
            throw invalidConfig();
        }
        return cmdStr;
    }

    private static List<String> readPatchedArgs(List<String> current, Map<String, Object> patch) {
        if (!patch.containsKey("args")) {
            return current;
        }
        if (!(patch.get("args") instanceof List<?> list)) {
            throw invalidConfig();
        }
        List<String> nextArgs = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String s)) {
                throw invalidConfig();
            }
            nextArgs.add(s);
        }
        return nextArgs;
    }

    private static String readPatchedCwd(String current, Map<String, Object> patch) {
        if (!patch.containsKey("cwd")) {
            return current;
        }
        Object rawCwd = patch.get("cwd");
        if (rawCwd != null && !(rawCwd instanceof String)) {
            throw invalidConfig();
        }
        return (String) rawCwd;
    }

    public static Map<String, String> mergeSecrets(
            Map<String, String> existingSecrets,
            McpTransport transport,
            Map<String, String> secretsUpsert,
            List<String> secretsRemove) {
        Map<String, String> upsertMap = copyValidatedUpserts(secretsUpsert);
        List<String> removeKeys = copyValidatedRemovals(secretsRemove);
        ensureNoSecretOverlap(transport, upsertMap, removeKeys);

        Map<String, String> merged = new LinkedHashMap<>(existingSecrets);
        if (transport == McpTransport.STREAMABLE_HTTP) {
            removeHttpMatchedKeys(merged, removeKeys, upsertMap.keySet());
        } else {
            for (String rk : removeKeys) {
                merged.remove(rk);
            }
        }
        merged.putAll(upsertMap);
        return merged;
    }

    private static Map<String, String> copyValidatedUpserts(Map<String, String> secretsUpsert) {
        Map<String, String> upsertMap = new LinkedHashMap<>();
        if (secretsUpsert == null) {
            return upsertMap;
        }
        for (Map.Entry<String, String> e : secretsUpsert.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getKey().isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
            }
            upsertMap.put(e.getKey(), e.getValue());
        }
        return upsertMap;
    }

    private static List<String> copyValidatedRemovals(List<String> secretsRemove) {
        List<String> removeKeys = new ArrayList<>();
        if (secretsRemove == null) {
            return removeKeys;
        }
        for (String k : secretsRemove) {
            if (k == null || k.isEmpty() || k.indexOf('\0') >= 0) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_invalid");
            }
            removeKeys.add(k);
        }
        return removeKeys;
    }

    private static void ensureNoSecretOverlap(
            McpTransport transport, Map<String, String> upsertMap, List<String> removeKeys) {
        for (String rk : removeKeys) {
            if (upsertMap.containsKey(rk)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_overlap");
            }
        }
        if (transport == McpTransport.STREAMABLE_HTTP) {
            Set<String> upsertLower = toLowerSet(upsertMap.keySet());
            for (String rk : removeKeys) {
                if (upsertLower.contains(rk.toLowerCase(Locale.ROOT))) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_secret_overlap");
                }
            }
        }
    }

    private static void removeHttpMatchedKeys(
            Map<String, String> merged, List<String> removeKeys, Set<String> upsertKeys) {
        Set<String> removeLower = toLowerSet(removeKeys);
        Set<String> upsertLower = toLowerSet(upsertKeys);
        merged.keySet()
                .removeIf(
                        oldKey -> {
                            String oldLower = oldKey.toLowerCase(Locale.ROOT);
                            return removeKeys.contains(oldKey)
                                    || removeLower.contains(oldLower)
                                    || upsertLower.contains(oldLower);
                        });
    }

    static void validateHttpUrl(String url) {
        if (url == null || url.isEmpty() || url.contains("?") || url.contains("#")) {
            throw invalidConfig();
        }
        if (containsAsciiControl(url)) {
            throw invalidConfig();
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw invalidConfig();
        }
        if (!isAllowedHttpsUri(uri)) {
            throw invalidConfig();
        }
    }

    private static boolean containsAsciiControl(String url) {
        for (int i = 0; i < url.length(); i++) {
            char ch = url.charAt(i);
            if (ch < 32 || ch == 127) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllowedHttpsUri(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        String authority = uri.getRawAuthority();
        int port = uri.getPort();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (host == null || host.isEmpty() || isCloudMetadataLiteral(host)) {
            return false;
        }
        if (uri.getRawUserInfo() != null || (authority != null && authority.contains("@"))) {
            return false;
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return false;
        }
        return port == -1 || (port >= 1 && port <= 65535);
    }

    private static boolean isCloudMetadataLiteral(String rawHost) {
        String host = stripBracketsAndZone(rawHost);
        if (CLOUD_METADATA_IPS.contains(host.toLowerCase(Locale.ROOT))) {
            return true;
        }
        // 仅当 host 本身是 IP 字面量时检查，避免触发 DNS 解析
        if (!isIpLiteral(host)) {
            return false;
        }
        return isMetadataIpAddress(host);
    }

    private static String stripBracketsAndZone(String rawHost) {
        String host = rawHost;
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int zoneIdx = host.indexOf('%');
        return zoneIdx >= 0 ? host.substring(0, zoneIdx) : host;
    }

    private static boolean isMetadataIpAddress(String host) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (CLOUD_METADATA_IPS.contains(addr.getHostAddress().toLowerCase(Locale.ROOT))) {
                return true;
            }
            if (addr instanceof Inet6Address inet6) {
                String mappedV4 = extractIpv4MappedAddress(inet6.getAddress());
                return mappedV4 != null && CLOUD_METADATA_IPS.contains(mappedV4);
            }
        } catch (UnknownHostException ignored) {
            return false;
        }
        return false;
    }

    private static String extractIpv4MappedAddress(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return null;
            }
        }
        if (bytes[10] != (byte) 0xff || bytes[11] != (byte) 0xff) {
            return null;
        }
        return (bytes[12] & 0xff)
                + "."
                + (bytes[13] & 0xff)
                + "."
                + (bytes[14] & 0xff)
                + "."
                + (bytes[15] & 0xff);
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
            if (p.isEmpty() || p.length() > 3 || !isAllDigits(p)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidHttpSecretName(String name) {
        if (!HTTP_TOKEN_PATTERN.matcher(name).matches()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return !RESERVED_HTTP_SECRET_NAMES.contains(lower) && !lower.startsWith("mcp-param-");
    }

    private static boolean isValidEnvironmentName(String name) {
        return ENV_NAME_PATTERN.matcher(name).matches();
    }

    private static Set<String> toLowerSet(Iterable<String> keys) {
        Set<String> result = new HashSet<>();
        for (String key : keys) {
            result.add(key.toLowerCase(Locale.ROOT));
        }
        return result;
    }

    static Map<String, Object> jsonObjectToMap(JsonNode node) {
        return JSON_MAPPER.convertValue(node, MAP_TYPE);
    }

    private static DomainException invalidConfig() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
    }
}
