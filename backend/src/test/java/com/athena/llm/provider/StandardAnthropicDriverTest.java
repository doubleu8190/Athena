package com.athena.llm.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StandardAnthropicDriverTest {

    private HttpServer server;
    private String baseUrl;
    private StandardAnthropicDriver driver;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http:" + "//127.0.0.1:" + server.getAddress().getPort();
        ProviderCatalogHttpSupport catalogHttp = new ProviderCatalogHttpSupport(
                new OkHttpClient(), SafePublicDns.forTestingAllowLocalhost(), new ObjectMapper());
        driver = new StandardAnthropicDriver(catalogHttp);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void defaultsAndResolveCatalogRootBase() {
        assertEquals(StandardAnthropicDriver.DRIVER_KEY, driver.key());
        assertFalse(driver.requiresBaseUrl());
        assertEquals(LlmProtocol.ANTHROPIC_MESSAGES, driver.defaultProtocol());

        LlmProviderEntity blank = new LlmProviderEntity();
        assertEquals(
                StandardAnthropicDriver.DEFAULT_BASE_URL,
                driver.resolveBaseUrl(blank, LlmProtocol.ANTHROPIC_MESSAGES));

        LlmProviderEntity withV1Models = new LlmProviderEntity();
        withV1Models.setCatalogBaseUrl(baseUrl + "/v1/models/");
        assertEquals(baseUrl, driver.resolveCatalogRootBase(withV1Models));

        LlmProviderEntity withBaseOnly = new LlmProviderEntity();
        withBaseOnly.setBaseUrl(baseUrl + "/v1/");
        assertEquals(baseUrl, driver.resolveCatalogRootBase(withBaseOnly));
    }

    @Test
    void discoverModels_paginatesWithCursorAndSendsAnthropicHeaders() {
        AtomicInteger calls = new AtomicInteger();
        List<String> queries = new ArrayList<>();
        List<String> apiKeys = new ArrayList<>();
        List<String> versions = new ArrayList<>();

        server.createContext("/v1/models", exchange -> {
            int n = calls.incrementAndGet();
            queries.add(exchange.getRequestURI().getRawQuery());
            apiKeys.add(exchange.getRequestHeaders().getFirst("x-api-key"));
            versions.add(exchange.getRequestHeaders().getFirst("anthropic-version"));
            String body = n == 1
                    ? """
                      {
                        "data": [
                          {"id": "claude-sonnet-4", "display_name": "Claude Sonnet 4"}
                        ],
                        "has_more": true,
                        "last_id": "claude-sonnet-4"
                      }
                      """
                    : """
                      {
                        "data": [
                          {"id": "claude-opus-4", "display_name": "Claude Opus 4"},
                          {"id": "claude-sonnet-4", "display_name": "Duplicate"}
                        ],
                        "has_more": false,
                        "last_id": "claude-opus-4"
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
        provider.setBaseUrl(baseUrl);
        RemoteModelCatalogResponse response = driver.discoverModels(provider, "sk-ant-test");

        assertEquals(2, calls.get());
        assertEquals(List.of("limit=100", "limit=100&after_id=claude-sonnet-4"), queries);
        assertEquals(List.of("sk-ant-test", "sk-ant-test"), apiKeys);
        assertEquals(
                List.of(
                        StandardAnthropicDriver.ANTHROPIC_VERSION,
                        StandardAnthropicDriver.ANTHROPIC_VERSION),
                versions);
        assertEquals(2, response.items().size());
        assertEquals("claude-sonnet-4", response.items().get(0).id());
        assertEquals("claude-opus-4", response.items().get(1).id());
    }

    @Test
    void discoverModels_stopsWhenCursorRepeats() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1/models", exchange -> {
            calls.incrementAndGet();
            String body = """
                    {
                      "data": [{"id": "claude-haiku"}],
                      "has_more": true,
                      "last_id": "claude-haiku"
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
        provider.setBaseUrl(baseUrl);
        RemoteModelCatalogResponse response = driver.discoverModels(provider, "sk-ant-test");

        assertEquals(2, calls.get());
        assertEquals(1, response.items().size());
    }
}
