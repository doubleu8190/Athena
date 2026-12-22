package com.athena.llm.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.enums.LlmProtocol;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class LlmProviderDriverRegistryTest {

    private LlmProviderDriverRegistry createRegistry() {
        ProviderCatalogHttpSupport catalogHttp = new ProviderCatalogHttpSupport(
                new OkHttpClient(), SafePublicDns.forTestingAllowLocalhost(), new ObjectMapper());
        LlmProviderDriver openAi = new StandardOpenAiDriver(catalogHttp);
        LlmProviderDriver anthropic = new StandardAnthropicDriver(catalogHttp);
        LlmProviderDriver openCodeGo = new OpenCodeGoDriver(
                catalogHttp,
                Set.of("opencode.ai"),
                List.of("/inference/go", "/zen/go"));
        // Deliberately pass in reverse order to verify canonical sorting
        return new LlmProviderDriverRegistry(List.of(openCodeGo, anthropic, openAi));
    }

    @Test
    void listAll_sortsByPreferredOrder() {
        LlmProviderDriverRegistry registry = createRegistry();
        List<String> keys = registry.listAll().stream().map(LlmProviderDriver::key).toList();
        assertEquals(
                List.of(
                        StandardOpenAiDriver.DRIVER_KEY,
                        StandardAnthropicDriver.DRIVER_KEY,
                        OpenCodeGoDriver.DRIVER_KEY),
                keys);
    }

    @Test
    void findByKey_handlesTrimAndExactLookup() {
        LlmProviderDriverRegistry registry = createRegistry();
        assertTrue(registry.findByKey("  standard_openai ").isPresent());
        assertEquals(
                StandardOpenAiDriver.DRIVER_KEY,
                registry.findByKey("standard_openai").orElseThrow().key());
        assertTrue(registry.findByKey("STANDARD_OPENAI").isEmpty());
        assertTrue(registry.findByKey("").isEmpty());
        assertTrue(registry.findByKey("   ").isEmpty());
        assertTrue(registry.findByKey(null).isEmpty());
        assertTrue(registry.findByKey("unknown_driver").isEmpty());
    }

    @Test
    void requireByKey_throws422ForUnknownOrBlankKey() {
        LlmProviderDriverRegistry registry = createRegistry();

        DomainException exUnknown =
                assertThrows(DomainException.class, () -> registry.requireByKey("no_such_driver"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, exUnknown.getStatus());
        assertEquals("llm_provider_driver_invalid", exUnknown.getCode());

        DomainException exBlank =
                assertThrows(DomainException.class, () -> registry.requireByKey(" "));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, exBlank.getStatus());
        assertEquals("llm_provider_driver_invalid", exBlank.getCode());
    }

    @Test
    void supportsProtocol_matchesDriverCapabilities() {
        LlmProviderDriverRegistry registry = createRegistry();

        assertTrue(registry.supportsProtocol("standard_openai", LlmProtocol.CHAT_COMPLETIONS));
        assertFalse(registry.supportsProtocol("standard_openai", LlmProtocol.ANTHROPIC_MESSAGES));

        assertTrue(registry.supportsProtocol("standard_anthropic", LlmProtocol.ANTHROPIC_MESSAGES));
        assertFalse(registry.supportsProtocol("standard_anthropic", LlmProtocol.CHAT_COMPLETIONS));

        assertTrue(registry.supportsProtocol("opencode_go", LlmProtocol.CHAT_COMPLETIONS));
        assertTrue(registry.supportsProtocol("opencode_go", LlmProtocol.ANTHROPIC_MESSAGES));

        assertFalse(registry.supportsProtocol("unknown", LlmProtocol.CHAT_COMPLETIONS));
        assertFalse(registry.supportsProtocol("standard_openai", null));
    }
}
