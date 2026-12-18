package com.athena.common;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提示词边界清洗与安全标签包裹工具：防止非系统数据中的伪造标签或换行注入突破上下文隔离边界。
 */
public final class PromptBoundarySanitizer {

    public static final String REFERENCE_CONTEXT_TAG = "reference_context";
    public static final String PROJECT_INSTRUCTIONS_TAG = "project_instructions";
    public static final String USER_WORK_PROFILE_TAG = "user_work_profile";
    public static final String USER_EXPLICIT_MEMORIES_TAG = "user_explicit_memories";
    public static final String USER_PINNED_MEMORIES_TAG = "user_pinned_memories";
    public static final String USER_RECALLED_MEMORIES_TAG = "user_recalled_memories";
    public static final String CONVERSATION_SUMMARY_TAG = "conversation_summary";
    public static final String RUN_EXECUTION_SUMMARY_TAG = "run_execution_summary";
    public static final String TRANSCRIPT_TO_SUMMARIZE_TAG = "transcript_to_summarize";
    public static final String WORKING_STATE_LEDGER_TAG = "working_state_ledger";
    public static final String CONTEXT_EPISODES_TAG = "context_episodes";

    private static final Set<String> RESERVED_BOUNDARY_TAGS = Set.of(
            REFERENCE_CONTEXT_TAG,
            PROJECT_INSTRUCTIONS_TAG,
            USER_WORK_PROFILE_TAG,
            USER_EXPLICIT_MEMORIES_TAG,
            USER_PINNED_MEMORIES_TAG,
            USER_RECALLED_MEMORIES_TAG,
            CONVERSATION_SUMMARY_TAG,
            RUN_EXECUTION_SUMMARY_TAG,
            TRANSCRIPT_TO_SUMMARIZE_TAG,
            WORKING_STATE_LEDGER_TAG,
            CONTEXT_EPISODES_TAG,
            "system");

    private static final int TARGET_TAG_PATTERN_CACHE_LIMIT = 64;

    private static final ConcurrentHashMap<String, Pattern> TARGET_TAG_PATTERN_CACHE = new ConcurrentHashMap<>();

    private static final Pattern RESERVED_BOUNDARY_PATTERN = compileBoundaryTagPattern(null);

    private PromptBoundarySanitizer() {
    }

    /**
     * 使用指定 XML 风格边界标签包裹不可信文本，并转义内容中可能逃逸边界的保留标签及目标标签。
     */
    public static String wrapTag(String tagName, String rawContent) {
        if (tagName == null || tagName.isBlank()) {
            return "";
        }
        String normalizedTag = tagName.trim();
        String escaped = sanitizeTagContent(normalizedTag, rawContent);
        return escaped.isEmpty() ? "" : "<" + normalizedTag + ">\n" + escaped + "\n</" + normalizedTag + ">";
    }

    /**
     * 仅清洗并转义不可信正文中的保留边界标签（用于带属性外层标签的场景）。
     */
    public static String sanitizeTagContent(String tagName, String rawContent) {
        if (rawContent == null) {
            return "";
        }
        String cleaned = stripDisallowedControlChars(normalizeLineEndings(rawContent)).strip();
        if (cleaned.isEmpty()) {
            return "";
        }
        String normalizedTag = tagName != null ? tagName.trim() : "";
        return escapeBoundaryTags(cleaned, normalizedTag);
    }

    /**
     * 将内联元数据字段清洗为单行文本：折叠换行与连续空白，移除控制字符，并按字符上限安全截断。
     */
    public static String sanitizeInlineField(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        boolean prevSpace = false;
        for (int i = 0; i < raw.length();) {
            int cp = raw.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == '\r' || cp == '\n' || cp == '\t' || Character.isWhitespace(cp)) {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else if (!Character.isISOControl(cp)) {
                sb.appendCodePoint(cp);
                prevSpace = false;
            }
            i += charCount;
        }
        String collapsed = sb.toString().trim();
        if (maxChars > 0 && collapsed.length() > maxChars) {
            int cut = maxChars;
            if (cut > 0 && Character.isHighSurrogate(collapsed.charAt(cut - 1))) {
                cut--;
            }
            return collapsed.substring(0, cut).trim();
        }
        return collapsed;
    }

    private static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String stripDisallowedControlChars(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == '\n' || cp == '\t' || !Character.isISOControl(cp)) {
                sb.appendCodePoint(cp);
            }
            i += charCount;
        }
        return sb.toString();
    }

    private static String escapeBoundaryTags(String text, String targetTag) {
        Pattern pattern = boundaryTagPattern(targetTag);
        return pattern.matcher(text)
                .replaceAll(m -> Matcher.quoteReplacement(m.group().replace("<", "&lt;").replace(">", "&gt;")));
    }

    private static Pattern boundaryTagPattern(String targetTag) {
        if (targetTag == null || targetTag.isBlank()) {
            return RESERVED_BOUNDARY_PATTERN;
        }
        String normalizedTag = targetTag.trim();
        String cacheKey = normalizedTag.toLowerCase(Locale.ROOT);
        if (RESERVED_BOUNDARY_TAGS.contains(cacheKey)) {
            return RESERVED_BOUNDARY_PATTERN;
        }
        Pattern cached = TARGET_TAG_PATTERN_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Pattern compiled = compileBoundaryTagPattern(normalizedTag);
        evictTargetTagPatternIfFull();
        Pattern existing = TARGET_TAG_PATTERN_CACHE.putIfAbsent(cacheKey, compiled);
        return existing != null ? existing : compiled;
    }

    private static void evictTargetTagPatternIfFull() {
        while (TARGET_TAG_PATTERN_CACHE.size() >= TARGET_TAG_PATTERN_CACHE_LIMIT) {
            String evictKey = TARGET_TAG_PATTERN_CACHE.keySet().stream().findAny().orElse(null);
            if (evictKey == null) {
                return;
            }
            TARGET_TAG_PATTERN_CACHE.remove(evictKey);
        }
    }

    private static Pattern compileBoundaryTagPattern(String targetTag) {
        Set<String> tagsToEscape = new LinkedHashSet<>(RESERVED_BOUNDARY_TAGS);
        if (targetTag != null && !targetTag.isBlank()) {
            tagsToEscape.add(targetTag.trim());
        }
        StringBuilder alt = new StringBuilder();
        for (String tag : tagsToEscape) {
            if (tag == null || tag.isBlank()) {
                continue;
            }
            if (alt.length() > 0) {
                alt.append('|');
            }
            alt.append(Pattern.quote(tag.trim()));
        }
        return Pattern.compile("(?i)<\\s*/?\\s*(?:" + alt + ")\\b[^>]*>");
    }
}
