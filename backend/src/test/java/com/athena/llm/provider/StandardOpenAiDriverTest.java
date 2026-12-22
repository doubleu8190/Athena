package com.athena.llm.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class StandardOpenAiDriverTest {

    private HttpServer server;
    private String baseUrl;
    private StandardOpenAiDriver driver;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http:" + "//127.0.0.1:" + server.getAddress().getPort() + "/v1";
        ProviderCatalogHttpSupport catalogHttp = new ProviderCatalogHttpSupport(
                new OkHttpClient(), SafePublicDns.forTestingAllowLocalhost(), new ObjectMapper());
        driver = new StandardOpenAiDriver(catalogHttp);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void metadataAndValidation_requireBaseUrl() {
        assertEquals(StandardOpenAiDriver.DRIVER_KEY, driver.key());
        assertTrue(driver.requiresBaseUrl());
        assertEquals(LlmProtocol.CHAT_COMPLETIONS, driver.defaultProtocol());

        DomainException ex = assertThrows(
                DomainException.class, () -> driver.validateProviderUrls(" ", null));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("llm_provider_base_url_invalid", ex.getCode());

        driver.validateProviderUrls(baseUrl, null);
    }

    @Test
    void resolveBaseUrl_stripsTrailingSlashes() {
        LlmProviderEntity provider = new LlmProviderEntity();
        provider.setBaseUrl(baseUrl + "///");
        assertEquals(baseUrl, driver.resolveBaseUrl(provider, LlmProtocol.CHAT_COMPLETIONS));
    }

    @Test
    void discoverModels_parsesDeduplicatesAndSendsBearerAuth() {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        server.createContext("/v1/models", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String payload = """
                    {
                      "data": [
                        {
                          "id": "gpt-4o",
                          "display_name": "GPT-4o",
                          "context_window": 128000,
                          "max_output_tokens": 16384
                        },
                        {
                          "id": "gpt-4o",
                          "display_name": "Duplicate GPT-4o"
                        },
                        {
                          "id": "gpt-4.1-mini",
                          "name": "GPT-4.1 Mini",
                          "context_length": 200000,
                          "max_completion_tokens": 32768
                        },
                        {
                          "id": "   "
                        }
                      ]
                    }
                    """;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        LlmProviderEntity provider = new LlmProviderEntity();
        provider.setBaseUrl(baseUrl);

        RemoteModelCatalogResponse response = driver.discoverModels(provider, "sk-test-123");
        assertEquals("Bearer sk-test-123", seenAuth.get());
        assertEquals(2, response.items().size());

        RemoteModelCatalogItem first = response.items().get(0);
        assertEquals("gpt-4o", first.id());
        assertEquals("GPT-4o", first.displayName());
        assertEquals(LlmProtocol.CHAT_COMPLETIONS, first.recommendedProtocol());
        assertEquals(128000, first.contextWindowTokens());
        assertEquals(16384, first.maxOutputTokens());

        RemoteModelCatalogItem second = response.items().get(1);
        assertEquals("gpt-4.1-mini", second.id());
        assertEquals("GPT-4.1 Mini", second.displayName());
        assertEquals(200000, second.contextWindowTokens());
        assertEquals(32768, second.maxOutputTokens());
    }
}
