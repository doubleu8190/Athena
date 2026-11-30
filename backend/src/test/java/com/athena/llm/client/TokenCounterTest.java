package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TokenCounterTest {

    private final TokenCounter counter = new TokenCounter();

    @Test
    void countsTokensWithCl100kAndO200kAndFallback() {
        assertEquals(0, counter.countTokens(null, "o200k_base"));
        assertEquals(0, counter.countTokens("", "cl100k_base"));

        int o200k = counter.countTokens("Hello, Athena Enterprise Agent Platform!", "o200k_base");
        int cl100k = counter.countTokens("Hello, Athena Enterprise Agent Platform!", "cl100k_base");
        int fallback = counter.countTokens("Hello, Athena Enterprise Agent Platform!", "unknown_enc");

        assertTrue(o200k > 0);
        assertTrue(cl100k > 0);
        assertEquals(o200k, fallback);
    }

    @Test
    void countsChineseAndMessageOverhead() {
        int plain = counter.countTokens("你好世界", "o200k_base");
        int msgTokens = counter.countMessageTokens("user", "你好世界", "o200k_base");
        assertTrue(plain > 0);
        assertTrue(msgTokens >= plain + 4);
    }
}
