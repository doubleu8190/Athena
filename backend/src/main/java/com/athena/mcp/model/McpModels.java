package com.athena.mcp.model;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.common.enums.SecretPurpose;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
            McpConfigValidator.validateHttpUrl(url);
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
            if (!node.isObject()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            boolean hasUrl = node.hasNonNull("url");
            boolean hasCommand = node.hasNonNull("command");
            if (hasUrl && hasCommand) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            if (hasUrl) {
                return deserializeHttpConfig(p, node);
            }
            if (hasCommand) {
                return deserializeStdioConfig(p, node);
            }
            throw JsonMappingException.from(p, "mcp_config_invalid");
        }

        private static StreamableHttpConfig deserializeHttpConfig(JsonParser p, JsonNode node)
                throws JsonMappingException {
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

        private static StdioConfig deserializeStdioConfig(JsonParser p, JsonNode node)
                throws JsonMappingException {
            JsonNode cmdNode = node.get("command");
            if (!cmdNode.isTextual()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            List<String> args = readStdioArgs(p, node.get("args"));
            String cwd = readStdioCwd(p, node.get("cwd"));
            try {
                return new StdioConfig(cmdNode.textValue(), args, cwd);
            } catch (DomainException e) {
                throw JsonMappingException.from(p, e.getCode(), e);
            }
        }

        private static List<String> readStdioArgs(JsonParser p, JsonNode argsNode)
                throws JsonMappingException {
            List<String> args = new ArrayList<>();
            if (argsNode == null || argsNode.isNull()) {
                return args;
            }
            if (!argsNode.isArray()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            for (JsonNode item : argsNode) {
                if (!item.isTextual()) {
                    throw JsonMappingException.from(p, "mcp_config_invalid");
                }
                args.add(item.textValue());
            }
            return args;
        }

        private static String readStdioCwd(JsonParser p, JsonNode cwdNode)
                throws JsonMappingException {
            if (cwdNode == null || cwdNode.isNull()) {
                return null;
            }
            if (!cwdNode.isTextual()) {
                throw JsonMappingException.from(p, "mcp_config_invalid");
            }
            return cwdNode.textValue();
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

        public static McpServerPatchRequest fromJsonNode(JsonNode body) {
            if (body == null || !body.isObject()) {
                throw invalidPatch();
            }
            Set<String> changedFields = extractChangedFields(body);
            int expectedVersion = readExpectedVersion(body);
            String scope = body.has("visibility_scope") ? readText(body.get("visibility_scope")) : null;
            return new McpServerPatchRequest(
                    expectedVersion,
                    body.has("name") ? readText(body.get("name")) : null,
                    body.has("config")
                            ? McpConfigValidator.jsonObjectToMap(requireObject(body.get("config")))
                            : null,
                    body.hasNonNull("secrets_upsert")
                            ? readSecrets(body.get("secrets_upsert"))
                            : null,
                    body.hasNonNull("secrets_remove")
                            ? readNames(body.get("secrets_remove"))
                            : null,
                    scope == null ? null : parseVisibilityScope(scope),
                    body.hasNonNull("owner_department_id")
                            ? readText(body.get("owner_department_id"))
                            : null,
                    body.hasNonNull("visibility_grants")
                            ? readGrants(body.get("visibility_grants"))
                            : null,
                    body.has("enabled") ? readBoolean(body.get("enabled")) : null,
                    body.has("rediscover") && readBoolean(body.get("rediscover")),
                    changedFields);
        }

        private static Set<String> extractChangedFields(JsonNode body) {
            Set<String> changedFields = new HashSet<>();
            body.fieldNames().forEachRemaining(changedFields::add);
            changedFields.remove("expected_config_version");
            changedFields.remove("rediscover");
            if (!MUTABLE_FIELDS.containsAll(changedFields)) {
                throw invalidPatch();
            }
            return changedFields;
        }

        private static int readExpectedVersion(JsonNode body) {
            JsonNode version = body.path("expected_config_version");
            if (!version.isIntegralNumber() || version.asInt() < 1) {
                throw invalidPatch();
            }
            return version.asInt();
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
            requireObject(node)
                    .properties()
                    .forEach(entry -> secrets.put(entry.getKey(), readText(entry.getValue())));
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
                    throw invalidPatch();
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
            String serverId,
            String remoteName,
            boolean requiresApproval,
            ToolSideEffectLevel sideEffectLevel,
            String displayName,
            String approvalSummaryTemplate,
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
                row.getServerId(),
                row.getRemoteName(),
                Boolean.TRUE.equals(row.getRequiresApproval()),
                normalizeSideEffectLevel(row.getSideEffectLevel()),
                row.getDisplayName(),
                row.getApprovalSummaryTemplate(),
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

    // ---------------- 校验与转换公开委派方法 ----------------

    public static McpServerConfig buildConfig(
            McpTransport transport, String url, String command, List<String> args, String cwd) {
        return McpConfigValidator.buildConfig(transport, url, command, args, cwd);
    }

    public static McpServerConfig buildConfig(
            String transportRaw, String url, String command, List<String> args, String cwd) {
        return McpConfigValidator.buildConfig(transportRaw, url, command, args, cwd);
    }

    public static VisibilityScope parseVisibilityScope(VisibilityScope scope) {
        return McpConfigValidator.parseVisibilityScope(scope);
    }

    public static VisibilityScope parseVisibilityScope(String raw) {
        return McpConfigValidator.parseVisibilityScope(raw);
    }

    public static String validateServerName(String rawName) {
        return McpConfigValidator.validateServerName(rawName);
    }

    public static Map<String, String> validateAndNormalizeSecrets(
            McpServerConfig config, Map<String, String> secrets) {
        return McpConfigValidator.validateAndNormalizeSecrets(config, secrets);
    }

    public static void validateSecretPlaceholders(
            McpServerConfig config, Map<String, String> secrets) {
        McpConfigValidator.validateSecretPlaceholders(config, secrets);
    }

    public static Set<String> extractConfigSecretPlaceholders(McpServerConfig config) {
        return McpConfigValidator.extractConfigSecretPlaceholders(config);
    }

    public static McpServerConfig mergeServerConfig(
            McpServerConfig existing, Map<String, Object> patch) {
        return McpConfigValidator.mergeServerConfig(existing, patch);
    }

    public static Map<String, String> mergeSecrets(
            Map<String, String> existingSecrets,
            McpTransport transport,
            Map<String, String> secretsUpsert,
            List<String> secretsRemove) {
        return McpConfigValidator.mergeSecrets(
                existingSecrets, transport, secretsUpsert, secretsRemove);
    }
}
