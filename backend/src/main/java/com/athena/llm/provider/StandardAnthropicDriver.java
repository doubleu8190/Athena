package com.athena.llm.provider;

import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RemoteModelCatalogItem;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 通用 Anthropic Messages 标准协议供应商驱动。
 */
@Component
public class StandardAnthropicDriver implements LlmProviderDriver {

    public static final String DRIVER_KEY = "standard_anthropic";
    public static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    public static final String DEFAULT_CATALOG_BASE_URL = "https://api.anthropic.com/v1";
    public static final String ANTHROPIC_VERSION = "2023-06-01";
    public static final int MAX_PAGES = 10;
    public static final int MAX_MODELS = 1_000;
    private static final int PAGE_LIMIT = 100;

    private final ProviderCatalogHttpSupport catalogHttpSupport;

    public StandardAnthropicDriver(ProviderCatalogHttpSupport catalogHttpSupport) {
        this.catalogHttpSupport = Objects.requireNonNull(catalogHttpSupport);
    }

    @Override
    public String key() {
        return DRIVER_KEY;
    }

    @Override
    public String displayName() {
        return "Anthropic 标准协议";
    }

    @Override
    public List<LlmProtocol> supportedProtocols() {
        return List.of(LlmProtocol.ANTHROPIC_MESSAGES);
    }

    @Override
    public LlmProtocol defaultProtocol() {
        return LlmProtocol.ANTHROPIC_MESSAGES;
    }

    @Override
    public Map<LlmProtocol, String> defaultBaseUrls() {
        return Map.of(LlmProtocol.ANTHROPIC_MESSAGES, DEFAULT_BASE_URL);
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
        return "填写 Anthropic 或兼容服务提供的 API Key";
    }

    @Override
    public void validateProviderUrls(String baseUrl, String catalogBaseUrl) {
        if (baseUrl != null && !baseUrl.isBlank()) {
            catalogHttpSupport.validateAdminBaseUrl(baseUrl, Set.of(), List.of());
        }
        if (catalogBaseUrl != null && !catalogBaseUrl.isBlank()) {
            catalogHttpSupport.validateAdminBaseUrl(catalogBaseUrl, Set.of(), List.of());
        }
    }

    @Override
    public String resolveBaseUrl(LlmProviderEntity provider, LlmProtocol protocol) {
        String configured = provider != null ? provider.getBaseUrl() : null;
        if (configured == null || configured.isBlank()) {
            return DEFAULT_BASE_URL;
        }
        return ProviderCatalogHttpSupport.stripTrailingSlashes(configured);
    }

    @Override
    public RemoteModelCatalogResponse discoverModels(
            LlmProviderEntity provider, String resolvedApiKey) {
        String rootBase = resolveCatalogRootBase(provider);
        List<RemoteModelCatalogItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String afterId = null;

        for (int page = 0; page < MAX_PAGES && items.size() < MAX_MODELS; page++) {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("limit", String.valueOf(PAGE_LIMIT));
            if (afterId != null && !afterId.isBlank()) {
                query.put("after_id", afterId);
            }
            JsonNode root = catalogHttpSupport.fetchJson(
                    rootBase,
                    "/v1/models",
                    query,
                    ProviderAuthScheme.X_API_KEY,
                    resolvedApiKey,
                    Map.of("anthropic-version", ANTHROPIC_VERSION),
                    Set.of(),
                    List.of());
            String lastId = appendPageItems(root, items, seen);
            boolean hasMore = root.path("has_more").asBoolean(false);
            String nextCursor = textField(root, "last_id");
            if (nextCursor == null || nextCursor.isBlank()) {
                nextCursor = lastId;
            }
            if (!hasMore || nextCursor == null || nextCursor.isBlank() || nextCursor.equals(afterId)) {
                break;
            }
            afterId = nextCursor;
        }
        return new RemoteModelCatalogResponse(List.copyOf(items));
    }

    String resolveCatalogRootBase(LlmProviderEntity provider) {
        String raw = firstNonBlank(
                provider != null ? provider.getCatalogBaseUrl() : null,
                provider != null ? provider.getBaseUrl() : null,
                DEFAULT_BASE_URL);
        String clean = catalogHttpSupport.validateAdminBaseUrl(raw, Set.of(), List.of());
        if (clean.endsWith("/models")) {
            clean = clean.substring(0, clean.length() - "/models".length());
        }
        if (clean.endsWith("/v1")) {
            clean = clean.substring(0, clean.length() - "/v1".length());
        }
        return clean;
    }

    private static String appendPageItems(
            JsonNode root, List<RemoteModelCatalogItem> items, Set<String> seen) {
        JsonNode data = root.get("data");
        if (data == null || !data.isArray()) {
            return null;
        }
        String lastId = null;
        for (JsonNode node : data) {
            if (items.size() >= MAX_MODELS) {
                break;
            }
            String id = textField(node, "id");
            if (id == null || id.isBlank()) {
                continue;
            }
            lastId = id;
            if (!seen.add(id)) {
                continue;
            }
            String displayName = firstNonBlank(
                    textField(node, "display_name"), textField(node, "name"), id);
            items.add(new RemoteModelCatalogItem(
                    id,
                    displayName,
                    LlmProtocol.ANTHROPIC_MESSAGES,
                    null,
                    null,
                    null,
                    null));
        }
        return lastId;
    }

    private static String textField(JsonNode node, String field) {
        JsonNode val = node != null ? node.get(field) : null;
        return val != null && val.isTextual() ? val.asText().strip() : null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
