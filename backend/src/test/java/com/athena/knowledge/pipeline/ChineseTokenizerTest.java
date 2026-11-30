package com.athena.knowledge.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ChineseTokenizer 单元测试：验证 jieba 搜索分词、英文标识符/版本号保留与 tsquery 安全构造。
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
    void tokenizeEmptyAndNullReturnsEmptyList() {
        assertEquals(List.of(), tokenizer.tokenize(null));
        assertEquals(List.of(), tokenizer.tokenize("   "));
    }

    @Test
    void buildTsQueryFiltersStopwordsAndEscapesSpecialChars() {
        List<String> tokens =
                tokenizer.tokenize("请问差旅报销的政策是什么？参考 HR-2026.01 和 v1.2");
        String tsQuery = tokenizer.buildTsQuery(tokens);
        assertFalse(tsQuery.isEmpty());
        assertFalse(tsQuery.contains("'的'"));
        assertFalse(tsQuery.contains("'什么'"));
        assertTrue(tsQuery.contains("'hr-2026.01'"));
        assertTrue(tsQuery.contains("'1.2'") || tsQuery.contains("'v1.2'"));
    }
}
