package com.athena.knowledge.pipeline;

import com.athena.common.SearchTextTokenizer;
import com.huaban.analysis.jieba.JiebaSegmenter;
import com.huaban.analysis.jieba.JiebaSegmenter.SegMode;
import com.huaban.analysis.jieba.SegToken;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 基于 jieba-analysis 搜索模式的确定性中文分词器（保留英文标识符与多段版本号）。
 */
@Component
public class ChineseTokenizer implements SearchTextTokenizer {

    public static final int MAX_KEYWORD_TOKENS = 20;

    private static final Pattern IDENTIFIER_PATTERN = Pattern
            .compile("[A-Za-z0-9](?:[A-Za-z0-9_.:/@+-]*[A-Za-z0-9])?(?:\\+\\+)?");

    private static final Pattern PRIORITY_IDENTIFIER_PATTERN = Pattern.compile(
            "^(?:(?=.*[A-Za-z])(?=.*\\d)[A-Za-z0-9_.:/@+-]+|\\d+(?:[._:/-]\\d+)+|[A-Za-z0-9._+-]+@[A-Za-z0-9.-]+)$");

    // 过滤高频中英文结构停用词（严格保留否定词与单字母等级）
    private static final Set<String> KEYWORD_STOPWORDS = Set.of(
            "的", "了", "在", "是", "和", "与", "及", "或", "也", "都", "就", "中", "里",
            "着", "过", "把", "被", "对", "从", "到", "为", "之", "其", "这", "那", "什么",
            "怎么", "怎样", "如何", "多少", "是否", "分别", "还是", "请问", "哪些", "哪个",
            "哪里", "为什么", "一下", "吗", "呢", "啊", "吧", "呀", "the", "an",
            "is", "are", "was", "were", "be", "been", "being", "of", "to", "in",
            "for", "on", "with", "at", "by", "from", "as", "and", "or", "if",
            "that", "this", "these", "those", "it", "its", "what", "which", "who",
            "whom", "where", "when", "why", "how", "do", "does", "did", "can",
            "could", "should", "would", "will", "please", "about", "into");

    private final JiebaSegmenter segmenter = new JiebaSegmenter();

    /**
     * 对输入文本分词并保留每次出现；只合并 Jieba 与正则对同一原文位置的重复识别。
     */
    public List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        Set<TokenOccurrence> seen = new HashSet<>();
        List<SegToken> segTokens = segmenter.process(text, SegMode.SEARCH);
        for (SegToken seg : segTokens) {
            if (seg.word != null) {
                String normalized = seg.word.trim().toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty() && normalized.codePoints().anyMatch(Character::isLetterOrDigit)) {
                    if (seen.add(new TokenOccurrence(normalized, seg.startOffset, seg.endOffset))) {
                        tokens.add(normalized);
                    }
                }
            }
        }
        Matcher matcher = IDENTIFIER_PATTERN.matcher(text);
        while (matcher.find()) {
            String ident = matcher.group(0).toLowerCase(Locale.ROOT);
            if (seen.add(new TokenOccurrence(ident, matcher.start(), matcher.end()))) {
                tokens.add(ident);
            }
        }
        return List.copyOf(tokens);
    }

    private record TokenOccurrence(String token, int startOffset, int endOffset) {
    }

    /**
     * 将分词结果拼接为空格分隔文本，供 Qdrant whitespace BM25 索引使用。
     */
    public String buildSearchDocumentText(String text) {
        List<String> tokens = tokenize(text);
        return String.join(" ", tokens);
    }

    /**
     * 从检索词中筛选高区分度词元并构造 Qdrant BM25 查询文本。
     */
    public String buildQueryText(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return "";
        }
        List<String> filtered = filterKeywordTokens(tokens);
        if (filtered.isEmpty()) {
            return "";
        }
        return String.join(" ", selectTopTokens(filtered));
    }

    private List<String> filterKeywordTokens(List<String> tokens) {
        List<String> filtered = new ArrayList<>();
        for (String token : tokens) {
            if (token == null) {
                continue;
            }
            String trimmed = token.trim().toLowerCase(Locale.ROOT);
            if (trimmed.isEmpty() || KEYWORD_STOPWORDS.contains(trimmed)) {
                continue;
            }
            // Query text uses the same whitespace token boundaries as document text.
            for (String part : trimmed.split("\\s+")) {
                if (!part.isEmpty() && !KEYWORD_STOPWORDS.contains(part)) {
                    filtered.add(part);
                }
            }
        }
        return filtered;
    }

    private List<String> selectTopTokens(List<String> filtered) {
        // 优先保留高区分度复合标识符（编号、版本号、日期、邮箱等），其余词元按原文顺序保留，不超过 MAX_KEYWORD_TOKENS 上限
        List<String> priority = new ArrayList<>();
        List<String> regular = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String t : filtered) {
            if (!seen.add(t)) {
                continue;
            }
            if (PRIORITY_IDENTIFIER_PATTERN.matcher(t).matches()) {
                priority.add(t);
            } else {
                regular.add(t);
            }
        }
        List<String> selected = new ArrayList<>(MAX_KEYWORD_TOKENS);
        appendUpToLimit(selected, priority);
        appendUpToLimit(selected, regular);
        return selected;
    }

    private static void appendUpToLimit(List<String> target, List<String> source) {
        for (String item : source) {
            if (target.size() >= MAX_KEYWORD_TOKENS) {
                return;
            }
            target.add(item);
        }
    }
}
