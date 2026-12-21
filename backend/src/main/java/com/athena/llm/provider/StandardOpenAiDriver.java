package com.athena.llm.provider;

import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RemoteModelCatalogItem;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 通用 OpenAI Chat Completions 标准协议供应商驱动。
 */
@Component
public class StandardOpenAiDriver implements LlmProviderDriver {

    public static final String DRIVER_KEY = "standard_openai";
    public static final int MAX_MODELS = 1_000;

    private final ProviderCatalogHttpSupport catalogHttpSupport;

    public StandardOpenAiDriver(ProviderCatalogHttpSupport catalogHttpSupport) {
        this.catalogHttpSupport = Objects.requireNonNull(catalogHttpSupport);
    }

    @Override
    public String key() {
        return DRIVER_KEY;
    }

    @Override
    public String displayName() {
        return "OpenAI 标准协议";
    }

    @Override
    public List<LlmProtocol> supportedProtocols() {
        return List.of(LlmProtocol.CHAT_COMPLETIONS);
    }

    @Override
    public LlmProtocol defaultProtocol() {
        return LlmProtocol.CHAT_COMPLETIONS;
    }

    @Override
    public Map<LlmProtocol, String> defaultBaseUrls() {
        return Map.of();
    }

    @Override
    public String defaultCatalogBaseUrl() {
        return null;
    }

    @Override
    public boolean requiresBaseUrl() {
        return true;
    }

    @Override
    public String authHint() {
        return "填写服务商提供的 Bearer API Key";
    }

    @Override
    public void validateProviderUrls(String baseUrl, String catalogBaseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_base_url_invalid");
        }
        catalogHttpSupport.validateAdminBaseUrl(baseUrl, Set.of(), List.of());
        if (catalogBaseUrl != null && !catalogBaseUrl.isBlank()) {
            catalogHttpSupport.validateAdminBaseUrl(catalogBaseUrl, Set.of(), List.of());
        }
    }

    @Override
    public String resolveBaseUrl(LlmProviderEntity provider, LlmProtocol protocol) {
        if (provider == null || provider.getBaseUrl() == null || provider.getBaseUrl().isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_base_url_invalid");
        }
        return ProviderCatalogHttpSupport.stripTrailingSlashes(provider.getBaseUrl());
    }

    @Override
    public RemoteModelCatalogResponse discoverModels(
            LlmProviderEntity provider, String resolvedApiKey) {
        String catalogBase = provider.getCatalogBaseUrl() != null
                && !provider.getCatalogBaseUrl().isBlank()
                ? provider.getCatalogBaseUrl()
                : provider.getBaseUrl();
        String normalizedBase = catalogHttpSupport.validateAdminBaseUrl(
                catalogBase, Set.of(), List.of());
        if (normalizedBase.endsWith("/models")) {
            normalizedBase = normalizedBase.substring(0, normalizedBase.length() - "/models".length());
        }
        JsonNode root = catalogHttpSupport.fetchJson(
                normalizedBase,
                "/models",
                Map.of(),
                ProviderAuthScheme.BEARER_TOKEN,
                resolvedApiKey,
                Map.of(),
                Set.of(),
                List.of());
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
            String displayName = firstNonBlank(textField(item, "name"), textField(item, "display_name"), id);
            Integer contextWindow = firstPositiveInt(
                    item, "context_window", "context_length", "max_context_tokens");
            Integer maxOutput = firstPositiveInt(
                    item, "max_output_tokens", "max_completion_tokens");
            items.add(new RemoteModelCatalogItem(
                    id,
                    displayName,
                    LlmProtocol.CHAT_COMPLETIONS,
                    contextWindow,
                    maxOutput,
                    null,
                    null));
        }
        return List.copyOf(items);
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

    private static Integer firstPositiveInt(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode val = node != null ? node.get(field) : null;
            if (val != null && val.isIntegralNumber() && val.asInt() > 0) {
                return val.asInt();
            }
        }
        return null;
    }
}
