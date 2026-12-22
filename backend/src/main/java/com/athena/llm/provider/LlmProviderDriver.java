package com.athena.llm.provider;

import com.athena.llm.client.LlmRequest;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import java.util.List;
import java.util.Map;

/**
 * 供应商驱动 SPI：声明协议支持、默认端点、认证方案、扩展请求头及远端模型目录发现规则。
 */
public interface LlmProviderDriver {

    String key();

    String displayName();

    List<LlmProtocol> supportedProtocols();

    LlmProtocol defaultProtocol();

    Map<LlmProtocol, String> defaultBaseUrls();

    String defaultCatalogBaseUrl();

    boolean requiresBaseUrl();

    String authHint();

    /**
     * 校验供应商配置的 base_url 与 catalog_base_url（供注册与编辑阶段统一复用）。
     */
    void validateProviderUrls(String baseUrl, String catalogBaseUrl);

    /**
     * 根据供应商实例与目标协议推导模型实际推理端点（供同步、手工创建与 base_url 级联更新复用）。
     */
    String resolveBaseUrl(LlmProviderEntity provider, LlmProtocol protocol);

    default ProviderAuthScheme resolveAuthScheme(LlmProtocol protocol) {
        return protocol == LlmProtocol.ANTHROPIC_MESSAGES
                ? ProviderAuthScheme.X_API_KEY
                : ProviderAuthScheme.BEARER_TOKEN;
    }

    default Map<String, String> buildExtraHeaders(RuntimeModelProfile runtime, LlmRequest request) {
        return Map.of();
    }

    RemoteModelCatalogResponse discoverModels(LlmProviderEntity provider, String resolvedApiKey);
}
