package com.athena.llm.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ProviderCatalogHttpSupportTest {

    private static final Set<String> GO_HOSTS = Set.of("opencode.ai");
    private static final List<String> GO_PREFIXES = List.of("/inference/go", "/zen/go");

    private HttpServer server;
    private String baseUrl;
    private ProviderCatalogHttpSupport support;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http:" + "//127.0.0.1:" + server.getAddress().getPort();
        support = new ProviderCatalogHttpSupport(
                new OkHttpClient(), SafePublicDns.forTestingAllowLocalhost(), new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void validateAdminBaseUrl_acceptsValidLocalAndDefaultAnthropicUrl() {
        assertEquals(
                StandardAnthropicDriver.DEFAULT_BASE_URL,
                support.validateAdminBaseUrl(
                        StandardAnthropicDriver.DEFAULT_BASE_URL + "/", Set.of(), List.of()));
        assertEquals(
                baseUrl + "/v1",
                support.validateAdminBaseUrl(baseUrl + "/v1/", Set.of(), List.of()));
        assertEquals(
                baseUrl + "/inference/go",
                support.validateAdminBaseUrl(
                        baseUrl + "/inference/go", Set.of("127.0.0.1"), GO_PREFIXES));
    }

    @Test
    void validateAdminBaseUrl_rejectsUnsafeUrls() {
        String httpsPrefix = "https:" + "//";
        List<String> invalidUrls = List.of(
                "http:" + "//remote.invalid/v1",
                httpsPrefix + "user:pass@127.0.0.1/v1",
                baseUrl + "/v1?foo=bar",
                baseUrl + "/v1#frag",
                baseUrl + "/v1/../admin",
                baseUrl + "/v1/%2e%2e/admin",
                baseUrl + "/v1%2fsecret",
                baseUrl + "\\evil",
                "ftp:" + "//127.0.0.1/v1",
                baseUrl + "/" + "a".repeat(2050));
        for (String url : invalidUrls) {
            DomainException ex = assertThrows(
                    DomainException.class,
                    () -> support.validateAdminBaseUrl(url, Set.of(), List.of()),
                    "Expected rejection for: " + url);
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
            assertEquals("llm_provider_base_url_invalid", ex.getCode());
        }
    }

    @Test
    void validateAdminBaseUrl_enforcesHostAndPathAllowlists() {
        DomainException badHost = assertThrows(
                DomainException.class,
                () -> support.validateAdminBaseUrl(
                        baseUrl + "/inference/go", GO_HOSTS, GO_PREFIXES));
        assertEquals("llm_provider_base_url_invalid", badHost.getCode());

        DomainException badPath = assertThrows(
                DomainException.class,
                () -> support.validateAdminBaseUrl(
                        baseUrl + "/other/path", Set.of("127.0.0.1"), GO_PREFIXES));
        assertEquals("llm_provider_base_url_invalid", badPath.getCode());
    }

    @Test
    void fetchJson_sendsAuthAndStripsProtectedExtraHeadersAndRejectsDisallowedQueryKeys() {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenApiKey = new AtomicReference<>();
        AtomicReference<String> seenVersion = new AtomicReference<>();
        AtomicReference<String> seenQuery = new AtomicReference<>();

        server.createContext("/models", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenApiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            seenVersion.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            seenQuery.set(exchange.getRequestURI().getRawQuery());
            writeJson(exchange, 200, "{\"data\":[{\"id\":\"m1\"}]}");
        });

        JsonNode node = support.fetchJson(
                baseUrl,
                "/models",
                Map.of("limit", "10", "after_id", "abc"),
                ProviderAuthScheme.X_API_KEY,
                "secret-key",
                Map.of(
                        "Authorization", "Bearer spoofed",
                        "x-api-key", "spoofed",
                        "content-type", "text/plain",
                        "anthropic-version", StandardAnthropicDriver.ANTHROPIC_VERSION),
                Set.of(),
                List.of());

        assertEquals("m1", node.path("data").get(0).path("id").asText());
        assertNull(seenAuth.get());
        assertEquals("secret-key", seenApiKey.get());
        assertEquals(StandardAnthropicDriver.ANTHROPIC_VERSION, seenVersion.get());
        assertEquals(
                Set.of("limit=10", "after_id=abc"),
                Set.of(seenQuery.get().split("&")));

        DomainException badQuery = assertThrows(
                DomainException.class,
                () -> support.fetchJson(
                        baseUrl,
                        "/models",
                        Map.of("evil", "1"),
                        ProviderAuthScheme.X_API_KEY,
                        "secret-key",
                        Map.of(),
                        Set.of(),
                        List.of()));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, badQuery.getStatus());
        assertEquals("llm_provider_base_url_invalid", badQuery.getCode());
    }

    @Test
    void fetchJson_mapsHttpErrorsAndInvalidPayload() {
        server.createContext("/401", exchange -> writeJson(exchange, 401, "{}"));
        server.createContext("/403", exchange -> writeJson(exchange, 403, "{}"));
        server.createContext("/404", exchange -> writeJson(exchange, 404, "{}"));
        server.createContext("/405", exchange -> writeJson(exchange, 405, "{}"));
        server.createContext("/500", exchange -> writeJson(exchange, 500, "{}"));
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", baseUrl + "/models");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/bad-json", exchange -> writeJson(exchange, 200, "not-json"));
        server.createContext("/too-big", exchange -> {
            byte[] payload = new byte[ProviderCatalogHttpSupport.MAX_CATALOG_RESPONSE_BYTES + 16];
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });

        assertError("/401", HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_catalog_auth_failed");
        assertError("/403", HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_catalog_auth_failed");
        assertError("/404", HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_catalog_unsupported");
        assertError("/405", HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_catalog_unsupported");
        assertError("/500", HttpStatus.BAD_GATEWAY, "llm_provider_catalog_unavailable");
        assertError("/redirect", HttpStatus.BAD_GATEWAY, "llm_provider_catalog_unavailable");
        assertError("/bad-json", HttpStatus.BAD_GATEWAY, "llm_provider_catalog_unavailable");
        assertError("/too-big", HttpStatus.BAD_GATEWAY, "llm_provider_catalog_unavailable");
    }

    private void assertError(String path, HttpStatus expectedStatus, String expectedCode) {
        DomainException ex = assertThrows(
                DomainException.class,
                () -> support.fetchJson(
                        baseUrl,
                        path,
                        Map.of(),
                        ProviderAuthScheme.BEARER_TOKEN,
                        "k",
                        Map.of(),
                        Set.of(),
                        List.of()));
        assertEquals(expectedStatus, ex.getStatus());
        assertEquals(expectedCode, ex.getCode());
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
