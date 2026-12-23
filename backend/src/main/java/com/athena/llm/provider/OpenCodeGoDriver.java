package com.athena.llm.provider;

import com.athena.llm.client.LlmRequest;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RemoteModelCatalogItem;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * OpenCode Go 专属网关驱动：支持多协议分流、x-opencode-session 路由头注入与目录协议过滤。
 */
@Component
public class OpenCodeGoDriver implements LlmProviderDriver {

    public static final String DRIVER_KEY = "opencode_go";
    public static final String DEFAULT_OPENAI_BASE_URL = "https://opencode.ai/inference/go/openai/v1";
    public static final String DEFAULT_ANTHROPIC_BASE_URL = "https://opencode.ai/inference/go/anthropic";
    public static final String DEFAULT_CATALOG_BASE_URL = "https://opencode.ai/inference/go/v1";
    public static final String SESSION_HEADER = "x-opencode-session";
    public static final int MAX_MODELS = 1_000;

    private static final Set<String> DEFAULT_ALLOWED_HOSTS = Set.of("opencode.ai");
    private static final List<String> DEFAULT_ALLOWED_PATH_PREFIXES = List.of("/inference/go", "/zen/go");

    private final ProviderCatalogHttpSupport catalogHttpSupport;
    private final Set<String> allowedHosts;
    private final List<String> allowedPathPrefixes;

    @Autowired
    public OpenCodeGoDriver(ProviderCatalogHttpSupport catalogHttpSupport) {
        this(catalogHttpSupport, DEFAULT_ALLOWED_HOSTS, DEFAULT_ALLOWED_PATH_PREFIXES);
    }

    OpenCodeGoDriver(
            ProviderCatalogHttpSupport catalogHttpSupport,
            Set<String> allowedHosts,
            List<String> allowedPathPrefixes) {
        this.catalogHttpSupport = Objects.requireNonNull(catalogHttpSupport);
        this.allowedHosts = allowedHosts != null ? Set.copyOf(allowedHosts) : Set.of();
        this.allowedPathPrefixes = allowedPathPrefixes != null ? List.copyOf(allowedPathPrefixes) : List.of();
    }

    @Override
    public String key() {
        return DRIVER_KEY;
    }

    @Override
    public String displayName() {
        return "OpenCode Go";
    }

    @Override
    public List<LlmProtocol> supportedProtocols() {
        return List.of(LlmProtocol.CHAT_COMPLETIONS, LlmProtocol.ANTHROPIC_MESSAGES);
    }

    @Override
    public LlmProtocol defaultProtocol() {
        return LlmProtocol.CHAT_COMPLETIONS;
    }

    @Override
    public Map<LlmProtocol, String> defaultBaseUrls() {
        Map<LlmProtocol, String> urls = new LinkedHashMap<>();
        urls.put(LlmProtocol.CHAT_COMPLETIONS, DEFAULT_OPENAI_BASE_URL);
        urls.put(LlmProtocol.ANTHROPIC_MESSAGES, DEFAULT_ANTHROPIC_BASE_URL);
        return Map.copyOf(urls);
    }

    @Override
    public String defaultCatalogBaseUrl() {
        return DEFAULT_CATALOG_BASE_URL;
    }

    @Override
    public boolean requiresBaseUrl() {
        return false;
    }

    @Override
    public String authHint() {
        return "填写 OpenCode Go 订阅 API Key（oc_sk_...）";
    }

    @Override
    public void validateProviderUrls(String baseUrl, String catalogBaseUrl) {
        if (baseUrl != null && !baseUrl.isBlank()) {
            catalogHttpSupport.validateAdminBaseUrl(baseUrl, allowedHosts, allowedPathPrefixes);
        }
        if (catalogBaseUrl != null && !catalogBaseUrl.isBlank()) {
            catalogHttpSupport.validateAdminBaseUrl(catalogBaseUrl, allowedHosts, allowedPathPrefixes);
        }
    }

    @Override
    public String resolveBaseUrl(LlmProviderEntity provider, LlmProtocol protocol) {
        LlmProtocol effective = protocol != null ? protocol : LlmProtocol.CHAT_COMPLETIONS;
        String configured = provider != null ? provider.getBaseUrl() : null;
        if (configured == null || configured.isBlank()) {
            return effective == LlmProtocol.ANTHROPIC_MESSAGES
                    ? DEFAULT_ANTHROPIC_BASE_URL
                    : DEFAULT_OPENAI_BASE_URL;
        }
        String clean = ProviderCatalogHttpSupport.stripTrailingSlashes(configured);
        String root = stripProtocolSuffix(clean);
        return effective == LlmProtocol.ANTHROPIC_MESSAGES
                ? root + "/anthropic"
                : root + "/openai/v1";
    }

    @Override
    public ProviderAuthScheme resolveAuthScheme(LlmProtocol protocol) {
        return protocol == LlmProtocol.ANTHROPIC_MESSAGES
                ? ProviderAuthScheme.X_API_KEY
                : ProviderAuthScheme.BEARER_TOKEN;
    }

    @Override
    public Map<String, String> buildExtraHeaders(RuntimeModelProfile runtime, LlmRequest request) {
        String sessionValue = null;
        if (request != null && request.sessionId() != null && !request.sessionId().isBlank()) {
            sessionValue = request.sessionId().strip();
        } else if (request != null
                && request.promptCacheKey() != null
                && !request.promptCacheKey().isBlank()) {
            sessionValue = request.promptCacheKey().strip();
        } else {
            sessionValue = "athena-" + UUID.randomUUID();
        }
        return Map.of(SESSION_HEADER, sessionValue);
    }

    @Override
    public RemoteModelCatalogResponse discoverModels(
            LlmProviderEntity provider, String resolvedApiKey) {
        String rawCatalog = provider != null
                && provider.getCatalogBaseUrl() != null
                && !provider.getCatalogBaseUrl().isBlank()
                        ? provider.getCatalogBaseUrl()
                        : DEFAULT_CATALOG_BASE_URL;
        String cleanBase = catalogHttpSupport.validateAdminBaseUrl(
                rawCatalog, allowedHosts, allowedPathPrefixes);
        if (cleanBase.endsWith("/models")) {
            cleanBase = cleanBase.substring(0, cleanBase.length() - "/models".length());
        }
        JsonNode root = catalogHttpSupport.fetchJson(
                cleanBase,
                "/models",
                Map.of(),
                ProviderAuthScheme.BEARER_TOKEN,
                resolvedApiKey,
                Map.of(),
                allowedHosts,
                allowedPathPrefixes);
        return new RemoteModelCatalogResponse(parseItems(root));
    }

    private List<RemoteModelCatalogItem> parseItems(JsonNode root) {
        JsonNode data = root.get("data");
        if (data == null || !data.isArray()) {
            return List.of();
        }
        List<RemoteModelCatalogItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : data) {
            if (items.size() >= MAX_MODELS) {
                break;
            }
            String id = textField(item, "id");
            if (id == null || id.isBlank() || !seen.add(id)) {
                continue;
            }
            LlmProtocol recommended = resolveModelProtocol(item, id);
            if (recommended == null) {
                continue;
            }
            String name = textField(item, "name");
            String displayName = name != null && !name.isBlank() ? name : id;
            Integer contextWindow = positiveIntField(item.path("limit"), "context");
            Integer maxOutput = positiveIntField(item.path("limit"), "output");
            Boolean supportsVision = parseSupportsVision(item.path("modalities").path("input"));
            Boolean supportsTools = parseSupportsTools(item.path("capabilities").path("tools"));
            items.add(new RemoteModelCatalogItem(
                    id,
                    displayName,
                    recommended,
                    contextWindow,
                    maxOutput,
                    supportsVision,
                    supportsTools));
        }
        return List.copyOf(items);
    }

    private static LlmProtocol resolveModelProtocol(JsonNode item, String modelId) {
        JsonNode apiNode = item.get("api");
        if (apiNode != null && apiNode.isObject()) {
            boolean hasChatCompletions = apiNode.has("chat-completions");
            boolean hasMessages = apiNode.has("messages");
            if (!hasChatCompletions && !hasMessages) {
                return null;
            }
            String recommendedApi = textField(item, "recommended_api");
            if ("messages".equalsIgnoreCase(recommendedApi) && hasMessages) {
                return LlmProtocol.ANTHROPIC_MESSAGES;
            }
            if ("chat-completions".equalsIgnoreCase(recommendedApi) && hasChatCompletions) {
                return LlmProtocol.CHAT_COMPLETIONS;
            }
            return hasMessages && !hasChatCompletions
                    ? LlmProtocol.ANTHROPIC_MESSAGES
                    : LlmProtocol.CHAT_COMPLETIONS;
        }
        String lowerId = modelId.toLowerCase(Locale.ROOT);
        return lowerId.startsWith("claude")
                ? LlmProtocol.ANTHROPIC_MESSAGES
                : LlmProtocol.CHAT_COMPLETIONS;
    }

    private static Boolean parseSupportsVision(JsonNode inputModalities) {
        if (inputModalities == null || !inputModalities.isArray()) {
            return null;
        }
        for (JsonNode entry : inputModalities) {
            if (entry.isTextual() && entry.asText().toLowerCase(Locale.ROOT).startsWith("image/")) {
                return Boolean.TRUE;
            }
        }
        return Boolean.FALSE;
    }

    private static Boolean parseSupportsTools(JsonNode toolsCap) {
        if (toolsCap == null || !toolsCap.isObject()) {
            return null;
        }
        JsonNode supported = toolsCap.get("supported");
        return supported != null && supported.isBoolean() ? supported.asBoolean() : null;
    }

    private static String stripProtocolSuffix(String url) {
        if (url.endsWith("/openai/v1")) {
            return url.substring(0, url.length() - "/openai/v1".length());
        }
        if (url.endsWith("/anthropic/v1")) {
            return url.substring(0, url.length() - "/anthropic/v1".length());
        }
        if (url.endsWith("/anthropic")) {
            return url.substring(0, url.length() - "/anthropic".length());
        }
        if (url.endsWith("/openai")) {
            return url.substring(0, url.length() - "/openai".length());
        }
        if (url.endsWith("/v1")) {
            return url.substring(0, url.length() - "/v1".length());
        }
        return url;
    }

    private static String textField(JsonNode node, String field) {
        JsonNode val = node != null ? node.get(field) : null;
        return val != null && val.isTextual() ? val.asText().strip() : null;
    }

    private static Integer positiveIntField(JsonNode node, String field) {
        JsonNode val = node != null ? node.get(field) : null;
        return val != null && val.isIntegralNumber() && val.asInt() > 0 ? val.asInt() : null;
    }
}
