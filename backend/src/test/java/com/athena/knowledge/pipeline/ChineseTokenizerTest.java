package com.athena.knowledge.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/**
 * ChineseTokenizer 单元测试：验证 jieba 搜索分词、英文标识符/版本号保留与 BM25 查询构造。
 */
class ChineseTokenizerTest {

    private final ChineseTokenizer tokenizer = new ChineseTokenizer();

    @Test
    void tokenizePreservesChineseTermsAndIdentifiersAndVersions() {
        List<String> tokens =
                tokenizer.tokenize("企业差旅报销标准 v2.1.0 与 3.14.1 以及 Athena-Core API 接口规范");
        assertTrue(tokens.contains("v2.1.0"));
        assertTrue(tokens.contains("3.14.1"));
        assertTrue(tokens.contains("athena-core"));
        assertTrue(tokens.contains("api"));
        assertTrue(tokens.contains("差旅") || tokens.contains("报销"));
    }

    @Test
    void preservesDocumentFrequenciesWithoutDoubleCountingIdentifierExtraction() {
        List<String> tokens = tokenizer.tokenize("报销 报销 报销 API API v2.1.0 v2.1.0 Athena-Core Athena-Core");
        assertEquals(3, Collections.frequency(tokens, "报销"));
        assertEquals(2, Collections.frequency(tokens, "api"));
        assertEquals(2, Collections.frequency(tokens, "v2.1.0"));
        assertEquals(2, Collections.frequency(tokens, "athena-core"));
        assertEquals(3, Collections.frequency(List.of(tokenizer.buildSearchDocumentText("报销 报销 报销").split(" ")), "报销"));
    }

    @Test
    void preservesOccurrencesAcrossCaseNormalizationAndUnicodeOffsets() {
        List<String> tokens = tokenizer.tokenize("🙂API API api ＡＰＩ 报销报销");
        assertEquals(4, Collections.frequency(tokens, "api"));
        assertEquals(2, Collections.frequency(tokens, "报销"));
    }

    @Test
    void queryDeduplicatesRepeatedWordsAndRetainsIdentifierPriorityAndLimit() {
        String text = "报销 报销 API API " + String.join(" ", java.util.stream.IntStream.range(0, 25)
                .mapToObj(i -> "term" + i).toList());
        List<String> query = List.of(tokenizer.buildQueryText(tokenizer.tokenize(text)).split(" "));
        assertEquals(20, query.size());
        assertEquals(query.size(), new java.util.HashSet<>(query).size());
        assertEquals("term0", query.get(0));
        assertEquals(List.of("报销", "api"), List.of(tokenizer.buildQueryText(tokenizer.tokenize("报销 报销 API API")).split(" ")));
    }

    @Test
    void tokenizeEmptyAndNullReturnsEmptyList() {
        assertEquals(List.of(), tokenizer.tokenize(null));
        assertEquals(List.of(), tokenizer.tokenize("   "));
    }

    @Test
    void buildQueryTextFiltersStopwordsAndPreservesIdentifiers() {
        List<String> tokens =
                tokenizer.tokenize("请问差旅报销的政策是什么？参考 HR-2026.01 和 v1.2");
        String queryText = tokenizer.buildQueryText(tokens);
        assertFalse(queryText.isEmpty());
        assertFalse(List.of(queryText.split(" ")).contains("的"));
        assertFalse(List.of(queryText.split(" ")).contains("什么"));
        assertTrue(queryText.contains("hr-2026.01"));
        assertTrue(queryText.contains("1.2") || queryText.contains("v1.2"));
    }

    @Test
    void stripsTrailingPunctuationFromIdentifiersVersionsAndStopwords() {
        List<String> tokens = tokenizer.tokenize("请参考 HR-2026.01. 与 v2.1.0: 以及 C++ 和 for:");
        assertTrue(tokens.contains("hr-2026.01"));
        assertTrue(tokens.contains("v2.1.0"));
        assertTrue(tokens.contains("c++"));
        assertFalse(tokens.contains("hr-2026.01."));
        assertFalse(tokens.contains("v2.1.0:"));
        assertFalse(tokens.contains("for:"));

        List<String> queryTokens = List.of(tokenizer.buildQueryText(tokens).split(" "));
        assertTrue(queryTokens.contains("hr-2026.01"));
        assertTrue(queryTokens.contains("v2.1.0"));
        assertTrue(queryTokens.contains("c++"));
        assertFalse(queryTokens.contains("for"));
    }

    @Test
    void extractsAndPrioritizesDigitLeadingCodesDatesAndEmails() {
        List<String> tokens =
                tokenizer.tokenize("常规词 2026-Q1 3GPP 2026-01-15 ops@athena.dev.");
        assertTrue(tokens.contains("2026-q1"));
        assertTrue(tokens.contains("3gpp"));
        assertTrue(tokens.contains("2026-01-15"));
        assertTrue(tokens.contains("ops@athena.dev"));
        assertFalse(tokens.contains("ops@athena.dev."));

        List<String> queryTokens = List.of(tokenizer.buildQueryText(tokens).split(" "));
        assertTrue(queryTokens.containsAll(List.of("2026-q1", "3gpp", "2026-01-15", "ops@athena.dev")));
        int regularIndex = queryTokens.indexOf("常规");
        assertTrue(regularIndex > queryTokens.indexOf("2026-q1"));
        assertTrue(regularIndex > queryTokens.indexOf("3gpp"));
        assertTrue(regularIndex > queryTokens.indexOf("2026-01-15"));
        assertTrue(regularIndex > queryTokens.indexOf("ops@athena.dev"));
    }

    @Test
    void preservesSingleLetterGradesInQueryText() {
        List<String> tokens = tokenizer.tokenize("A级供应商 绩效 A 等级");
        List<String> queryTokens = List.of(tokenizer.buildQueryText(tokens).split(" "));
        assertTrue(queryTokens.contains("a"));
    }
}
