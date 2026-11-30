package com.athena.mcp.model;

import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.model.GrantTargetType;
import com.athena.access.model.VisibilityScope;
import com.athena.common.SecretPurpose;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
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
 * MCP Server 请求/响应 DTO、连接配置校验与秘密合并规则（对齐 Athena_v2 domain/mcp & api/dto/mcp）。
 */
public final class McpModels {

    private McpModels() {}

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
     * 支持的 MCP 传输类型。
     */
    public enum McpTransport {
        STREAMABLE_HTTP("streamable_http"),
        STDIO("stdio");

        private final String value;

        McpTransport(String value) {
            this.value = value;
        }

        @JsonValue
        public String value() {
            return value;
        }

        public static McpTransport fromValue(String raw) {
            for (McpTransport t : values()) {
                if (t.value.equals(raw)) {
                    return t;
                }
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
    }

    /**
     * 严格连接配置密封接口。
     */
    public sealed interface McpServerConfig permits StreamableHttpConfig, StdioConfig {
        McpTransport transport();

        SecretPurpose secretPurpose();
    }

    /**
     * Streamable HTTP 连接配置（仅允许 HTTPS，拒绝凭据、查询串、片段、控制字符与云元数据 IP）。
     */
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

    public record DiscoveredMcpTool(
            String remoteName, String description, Map<String, Object> inputSchema) {}

    public record VisibilityGrantRequest(
            String targetType, String targetId, Boolean includeSubdepartments) {

        public VisibilityGrantInput toDomain() {
            if (targetType == null || targetId == null || targetId.isBlank()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            GrantTargetType type;
            try {
                type = GrantTargetType.fromValue(targetType);
            } catch (IllegalArgumentException e) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            return new VisibilityGrantInput(
                    type, targetId, Boolean.TRUE.equals(includeSubdepartments));
        }
    }

    public record McpServerCreateRequest(
            String name,
            String transport,
            String url,
            String command,
            List<String> args,
            String cwd,
            Map<String, String> secrets,
            String visibilityScope,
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
            String transport,
            String url,
            String command,
            List<String> args,
            String cwd,
            Map<String, String> secrets,
            String visibilityScope,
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
            boolean nameSet,
            String name,
            boolean configSet,
            Map<String, Object> config,
            boolean secretsUpsertSet,
            Map<String, String> secretsUpsert,
            boolean secretsRemoveSet,
            List<String> secretsRemove,
            boolean visibilityScopeSet,
            VisibilityScope visibilityScope,
            boolean ownerDepartmentIdSet,
            String ownerDepartmentId,
            boolean visibilityGrantsSet,
            List<VisibilityGrantInput> visibilityGrants,
            boolean enabledSet,
            Boolean enabled,
            boolean rediscover) {

        public static McpServerPatchRequest fromJsonNode(JsonNode body) {
            if (body == null || !body.isObject()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            Set<String> allowedKeys =
                    Set.of(
                            "expected_config_version",
                            "name",
                            "config",
                            "secrets_upsert",
                            "secrets_remove",
                            "visibility_scope",
                            "owner_department_id",
                            "visibility_grants",
                            "enabled",
                            "rediscover");
            var fieldNames = body.fieldNames();
            while (fieldNames.hasNext()) {
                if (!allowedKeys.contains(fieldNames.next())) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
            }

            JsonNode versionNode = body.get("expected_config_version");
            if (versionNode == null || !versionNode.isIntegralNumber() || versionNode.asInt() < 1) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
            }
            int expectedVersion = versionNode.asInt();

            boolean nameSet = body.has("name");
            String name = null;
            if (nameSet) {
                JsonNode n = body.get("name");
                if (n.isNull() || !n.isTextual()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                name = n.asText();
            }

            boolean configSet = body.has("config");
            Map<String, Object> config = null;
            if (configSet) {
                JsonNode c = body.get("config");
                if (c.isNull() || !c.isObject()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                config = jsonObjectToMap(c);
            }

            boolean secretsUpsertSet = body.has("secrets_upsert");
            Map<String, String> secretsUpsert = null;
            if (secretsUpsertSet) {
                JsonNode su = body.get("secrets_upsert");
                if (!su.isNull()) {
                    if (!su.isObject()) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                    }
                    secretsUpsert = new LinkedHashMap<>();
                    var fields = su.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        if (!entry.getValue().isTextual()) {
                            throw new DomainException(
                                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                        }
                        secretsUpsert.put(entry.getKey(), entry.getValue().asText());
                    }
                }
            }

            boolean secretsRemoveSet = body.has("secrets_remove");
            List<String> secretsRemove = null;
            if (secretsRemoveSet) {
                JsonNode sr = body.get("secrets_remove");
                if (!sr.isNull()) {
                    if (!sr.isArray()) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                    }
                    secretsRemove = new ArrayList<>();
                    for (JsonNode item : sr) {
                        if (!item.isTextual()) {
                            throw new DomainException(
                                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                        }
                        secretsRemove.add(item.asText());
                    }
                }
            }

            boolean visibilityScopeSet = body.has("visibility_scope");
            VisibilityScope visibilityScope = null;
            if (visibilityScopeSet) {
                JsonNode vs = body.get("visibility_scope");
                if (vs.isNull() || !vs.isTextual()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                visibilityScope = parseVisibilityScope(vs.asText());
            }

            boolean ownerDepartmentIdSet = body.has("owner_department_id");
            String ownerDepartmentId = null;
            if (ownerDepartmentIdSet) {
                JsonNode od = body.get("owner_department_id");
                if (!od.isNull()) {
                    if (!od.isTextual()) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                    }
                    ownerDepartmentId = od.asText();
                }
            }

            boolean visibilityGrantsSet = body.has("visibility_grants");
            List<VisibilityGrantInput> visibilityGrants = null;
            if (visibilityGrantsSet) {
                JsonNode vg = body.get("visibility_grants");
                if (!vg.isNull()) {
                    if (!vg.isArray()) {
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                    }
                    visibilityGrants = new ArrayList<>();
                    for (JsonNode item : vg) {
                        if (!item.isObject()) {
                            throw new DomainException(
                                    HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                        }
                        String targetType =
                                item.has("target_type") && item.get("target_type").isTextual()
                                        ? item.get("target_type").asText()
                                        : null;
                        String targetId =
                                item.has("target_id") && item.get("target_id").isTextual()
                                        ? item.get("target_id").asText()
                                        : null;
                        Boolean includeSub =
                                item.has("include_subdepartments")
                                                && item.get("include_subdepartments").isBoolean()
                                        ? item.get("include_subdepartments").asBoolean()
                                        : Boolean.FALSE;
                        visibilityGrants.add(
                                new VisibilityGrantRequest(targetType, targetId, includeSub)
                                        .toDomain());
                    }
                }
            }

            boolean enabledSet = body.has("enabled");
            Boolean enabled = null;
            if (enabledSet) {
                JsonNode en = body.get("enabled");
                if (en.isNull() || !en.isBoolean()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                enabled = en.asBoolean();
            }

            boolean rediscover = false;
            if (body.has("rediscover")) {
                JsonNode rd = body.get("rediscover");
                if (!rd.isBoolean()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                rediscover = rd.asBoolean();
            }

            return new McpServerPatchRequest(
                    expectedVersion,
                    nameSet,
                    name,
                    configSet,
                    config,
                    secretsUpsertSet,
                    secretsUpsert,
                    secretsRemoveSet,
                    secretsRemove,
                    visibilityScopeSet,
                    visibilityScope,
                    ownerDepartmentIdSet,
                    ownerDepartmentId,
                    visibilityGrantsSet,
                    visibilityGrants,
                    enabledSet,
                    enabled,
                    rediscover);
        }

        public boolean hasMutation() {
            return nameSet
                    || configSet
                    || secretsUpsertSet
                    || secretsRemoveSet
                    || visibilityScopeSet
                    || ownerDepartmentIdSet
                    || visibilityGrantsSet
                    || enabledSet
                    || rediscover;
        }
    }

    public record McpServerEnabledRequest(Boolean enabled, Integer expectedConfigVersion) {}

    public record McpHttpConfigResponse(String url) {}

    public record McpStdioConfigResponse(String command, List<String> args, String cwd) {}

    public record McpSecretMetadataResponse(String name, boolean hasValue) {}

    public record McpServerResponse(
            String id,
            String name,
            String transport,
            Object config,
            List<McpSecretMetadataResponse> secrets,
            int configVersion,
            boolean enabled,
            String visibilityScope,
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
            String transportRaw, String url, String command, List<String> args, String cwd) {
        if (transportRaw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        McpTransport transport = McpTransport.fromValue(transportRaw);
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

    public static McpServerConfig parseStoredConfig(
            String transportRaw, Map<String, Object> configJson) {
        if (transportRaw == null || configJson == null) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_config_invalid");
        }
        McpTransport transport = McpTransport.fromValue(transportRaw);
        if (transport == McpTransport.STREAMABLE_HTTP) {
            Object urlObj = configJson.get("url");
            if (!(urlObj instanceof String url)) {
                throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_config_invalid");
            }
            return new StreamableHttpConfig(url);
        }
        Object cmdObj = configJson.get("command");
        if (!(cmdObj instanceof String cmd)) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_config_invalid");
        }
        List<String> args = new ArrayList<>();
        Object argsObj = configJson.get("args");
        if (argsObj instanceof List<?> rawList) {
            for (Object item : rawList) {
                if (item instanceof String s) {
                    args.add(s);
                }
            }
        }
        String cwd = configJson.get("cwd") instanceof String s ? s : null;
        return new StdioConfig(cmd, args, cwd);
    }

    public static Map<String, Object> toConfigJson(McpServerConfig config) {
        Map<String, Object> json = new LinkedHashMap<>();
        if (config instanceof StreamableHttpConfig http) {
            json.put("url", http.url());
        } else if (config instanceof StdioConfig stdio) {
            json.put("command", stdio.command());
            json.put("args", stdio.args());
            json.put("cwd", stdio.cwd());
        }
        return json;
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
