package com.athena.mcp.model;

import com.athena.access.enums.VisibilityScope;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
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
 * MCP 连接配置、URL/SSRF 防护、秘密校验与合并的纯规则辅助类。
 */
final class McpConfigValidator {

    private static final Pattern SECRET_PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.-]*)\\}");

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

    private McpConfigValidator() {
    }

    static McpServerConfig buildConfig(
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

    static McpServerConfig buildConfig(
            String transportRaw, String url, String command, List<String> args, String cwd) {
        if (transportRaw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        McpTransport transport;
        try {
            transport = McpTransport.fromValue(transportRaw);
        } catch (IllegalArgumentException e) {
            throw invalidConfig();
        }
        return buildConfig(transport, url, command, args, cwd);
    }

    static VisibilityScope parseVisibilityScope(VisibilityScope scope) {
        if (scope == null) {
            return VisibilityScope.COMPANY;
        }
        if (scope == VisibilityScope.COMPANY || scope == VisibilityScope.DEPARTMENT) {
            return scope;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
    }

    static VisibilityScope parseVisibilityScope(String raw) {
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

    static String validateServerName(String rawName) {
        if (rawName == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_server_name_invalid");
        }
        String normalized = rawName.trim();
        if (normalized.isEmpty() || normalized.length() > McpModels.MAX_NAME_LENGTH) {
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

    static Map<String, String> validateAndNormalizeSecrets(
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

    static McpServerConfig mergeServerConfig(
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

    static Map<String, String> mergeSecrets(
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
        if (name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (RESERVED_HTTP_SECRET_NAMES.contains(lower) || lower.startsWith("mcp-param-")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            if (!isHttpTokenChar(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHttpTokenChar(char ch) {
        return (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9')
                || "!#$%&'*+-.^_`|~".indexOf(ch) >= 0;
    }

    private static boolean isValidEnvironmentName(String name) {
        if (name.isEmpty() || !isEnvStartChar(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!isEnvBodyChar(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isEnvStartChar(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_';
    }

    private static boolean isEnvBodyChar(char ch) {
        return isEnvStartChar(ch) || (ch >= '0' && ch <= '9');
    }

    private static Set<String> toLowerSet(Iterable<String> keys) {
        Set<String> result = new HashSet<>();
        for (String key : keys) {
            result.add(key.toLowerCase(Locale.ROOT));
        }
        return result;
    }

    static Map<String, Object> jsonObjectToMap(JsonNode node) {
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

    private static DomainException invalidConfig() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
    }
}
