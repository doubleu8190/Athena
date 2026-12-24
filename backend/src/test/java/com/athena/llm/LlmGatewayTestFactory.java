package com.athena.llm;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmGatewayService;
import com.athena.llm.client.LlmRateLimiter;
import com.athena.llm.client.LlmStreamWatchdog;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.provider.OpenCodeGoDriver;
import com.athena.llm.provider.ProviderCatalogHttpSupport;
import com.athena.llm.provider.SafePublicDns;
import com.athena.llm.provider.StandardAnthropicDriver;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.llm.provider.protocol.AnthropicMessagesAdapter;
import com.athena.llm.provider.protocol.OpenAiChatCompletionsAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import okhttp3.OkHttpClient;

/**
 * 测试专用真实 LLM 网关装配工厂（零 Mock / 零 Proxy，本地 JDK HttpServer 放行 localhost）。
 */
public final class LlmGatewayTestFactory {

    private LlmGatewayTestFactory() {
    }

    public static LlmProviderDriverRegistry createDriverRegistry(
            OkHttpClient httpClient, ObjectMapper objectMapper) {
        OkHttpClient client = httpClient != null ? httpClient : new OkHttpClient();
        ObjectMapper mapper = objectMapper != null ? objectMapper : JacksonConfig.sharedJsonMapper();
        SafePublicDns dns = SafePublicDns.forTestingAllowLocalhost();
        ProviderCatalogHttpSupport catalogSupport = new ProviderCatalogHttpSupport(client, dns, mapper);
        return new LlmProviderDriverRegistry(List.of(
                new StandardOpenAiDriver(catalogSupport),
                new StandardAnthropicDriver(catalogSupport),
                new OpenCodeGoDriver(catalogSupport)));
    }

    public static LlmClient createGateway(OkHttpClient httpClient, LlmProperties llmProperties) {
        LlmProperties effective = llmProperties != null ? llmProperties : LlmProperties.defaults();
        LlmRateLimiter rateLimiter = new LlmRateLimiter(null, effective);
        return createGateway(httpClient, effective, rateLimiter);
    }

    public static LlmClient createGateway(
            OkHttpClient httpClient, LlmProperties llmProperties, LlmRateLimiter rateLimiter) {
        OkHttpClient client = httpClient != null ? httpClient : new OkHttpClient();
        LlmProperties effective = llmProperties != null ? llmProperties : LlmProperties.defaults();
        ObjectMapper mapper = JacksonConfig.sharedJsonMapper();
        SafePublicDns dns = SafePublicDns.forTestingAllowLocalhost();
        LlmStreamWatchdog watchdog = new LlmStreamWatchdog();
        LlmProviderDriverRegistry registry = createDriverRegistry(client, mapper);
        return new LlmGatewayService(
                List.of(
                        new OpenAiChatCompletionsAdapter(client, dns, watchdog),
                        new AnthropicMessagesAdapter(client, dns, watchdog, mapper)),
                registry,
                effective,
                rateLimiter);
    }
}
