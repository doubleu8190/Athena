package com.athena.llm.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.client.LlmRequest;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RemoteModelCatalogItem;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenCodeGoDriverTest {

    private HttpServer server;
    private String localBaseUrl;
    private OpenCodeGoDriver localDriver;
    private OpenCodeGoDriver defaultDriver;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        localBaseUrl = "http:" + "//127.0.0.1:" + server.getAddress().getPort() + "/inference/go";
        ProviderCatalogHttpSupport catalogHttp = new ProviderCatalogHttpSupport(
                new OkHttpClient(), SafePublicDns.forTestingAllowLocalhost(), new ObjectMapper());
        defaultDriver = new OpenCodeGoDriver(
                catalogHttp,
                Set.of("opencode.ai"),
                List.of("/inference/go", "/zen/go"));
        localDriver = new OpenCodeGoDriver(
                catalogHttp, Set.of("127.0.0.1"), List.of("/inference/go", "/zen/go"));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void validateProviderUrls_enforcesHostAndPathAllowlists() {
        localDriver.validateProviderUrls(localBaseUrl + "/openai/v1", localBaseUrl);
        assertThrows(
                DomainException.class,
                () -> defaultDriver.validateProviderUrls(localBaseUrl, null));
        assertThrows(
                DomainException.class,
                () -> localDriver.validateProviderUrls(
                        "http:" + "//127.0.0.1:" + server.getAddress().getPort() + "/forbidden",
                        null));
    }

    @Test
    void resolveBaseUrlAndAuthScheme_switchByProtocol() {
        LlmProviderEntity provider = new LlmProviderEntity();
        provider.setBaseUrl(localBaseUrl + "/openai/v1/");
        assertEquals(
                localBaseUrl + "/openai/v1",
                localDriver.resolveBaseUrl(provider, LlmProtocol.CHAT_COMPLETIONS));
        assertEquals(
                localBaseUrl + "/anthropic",
                localDriver.resolveBaseUrl(provider, LlmProtocol.ANTHROPIC_MESSAGES));

        assertEquals(
                ProviderAuthScheme.BEARER_TOKEN,
                defaultDriver.resolveAuthScheme(LlmProtocol.CHAT_COMPLETIONS));
        assertEquals(
                ProviderAuthScheme.X_API_KEY,
                defaultDriver.resolveAuthScheme(LlmProtocol.ANTHROPIC_MESSAGES));
    }

    @Test
    void buildExtraHeaders_usesSessionIdThenPromptCacheKeyThenUuid() {
        LlmRequest withSession = LlmRequest.builder()
                .sessionId("sess-123")
                .promptCacheKey("cache-456")
                .build();
        assertEquals(
                Map.of("x-opencode-session", "sess-123"),
                defaultDriver.buildExtraHeaders(null, withSession));

        LlmRequest withCacheKey = LlmRequest.builder()
                .promptCacheKey("cache-456")
                .build();
        assertEquals(
                Map.of("x-opencode-session", "cache-456"),
                defaultDriver.buildExtraHeaders(null, withCacheKey));

        LlmRequest empty = LlmRequest.builder().build();
        String generated = defaultDriver.buildExtraHeaders(null, empty).get("x-opencode-session");
        assertTrue(generated != null && generated.startsWith("athena-"));
    }

    @Test
    void discoverModels_filtersByApiAndParsesCapabilities() {
        server.createContext("/inference/go/models", exchange -> {
            String body = """
                    {
                      "data": [
                        {
                          "id": "claude-sonnet-4",
                          "name": "Claude Sonnet 4",
                          "api": {"messages": {}},
                          "limit": {"context": 200000, "output": 16384},
                          "modalities": {"input": ["text", "image/png"]},
                          "capabilities": {"tools": {"supported": true}}
                        },
                        {
                          "id": "glm-5",
                          "display_name": "GLM 5",
                          "recommended_api": "chat-completions",
                          "api": {"chat-completions": {}, "messages": {}},
                          "limit": {"context": 128000, "output": 8192},
                          "modalities": {"input": ["text"]},
                          "capabilities": {"tools": {"supported": false}}
                        },
                        {
                          "id": "unsupported-embed",
                          "api": {"embeddings": {}}
                        }
                      ]
                    }
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        LlmProviderEntity provider = new LlmProviderEntity();
        provider.setCatalogBaseUrl(localBaseUrl);
        RemoteModelCatalogResponse response = localDriver.discoverModels(provider, "oc_key");

        assertEquals(2, response.items().size());

        RemoteModelCatalogItem claude = response.items().get(0);
        assertEquals("claude-sonnet-4", claude.id());
        assertEquals(LlmProtocol.ANTHROPIC_MESSAGES, claude.recommendedProtocol());
        assertEquals(200000, claude.contextWindowTokens());
        assertEquals(16384, claude.maxOutputTokens());
        assertTrue(Boolean.TRUE.equals(claude.supportsVision()));
        assertTrue(Boolean.TRUE.equals(claude.supportsTools()));

        RemoteModelCatalogItem glm = response.items().get(1);
        assertEquals("glm-5", glm.id());
        assertEquals(LlmProtocol.CHAT_COMPLETIONS, glm.recommendedProtocol());
        assertFalse(Boolean.TRUE.equals(glm.supportsVision()));
        assertFalse(Boolean.TRUE.equals(glm.supportsTools()));
    }
}
