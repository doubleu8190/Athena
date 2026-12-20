package com.athena.tool.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class ApprovalSummaryText {

    static final int MAX_VALUE_CHARS = 500;
    private static final int MAX_MAP_PREVIEW_ENTRIES = 4;
    private static final int MAX_LIST_PREVIEW_ITEMS = 2;
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "secret", "token", "password", "passwd", "api_key", "apikey", "credential", "operator_id");
    private static final List<String> ITEM_LABEL_KEYS = List.of(
            "name", "title", "label", "candidate_name", "req_id", "application_id", "offer_id", "id");

    private ApprovalSummaryText() {
    }

    static String format(Object value) {
        if (value == null) {
            return "无";
        }
        if (value instanceof Boolean bool) {
            return bool ? "是" : "否";
        }
        if (value instanceof Number) {
            return String.valueOf(value);
        }
        if (value instanceof String text) {
            return truncate(sanitize(text), MAX_VALUE_CHARS);
        }
        if (value instanceof List<?> list) {
            return formatList(list);
        }
        if (value instanceof Map<?, ?> map) {
            return formatMap(map);
        }
        return truncate(sanitize(String.valueOf(value)), MAX_VALUE_CHARS);
    }

    static String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder result = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (Character.getType(ch) != Character.CONTROL || ch == '\n' || ch == '\t') {
                result.append(ch);
            }
        }
        return result.toString();
    }

    static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 1) + "…";
    }

    private static String formatList(List<?> list) {
        if (list.isEmpty()) {
            return "无";
        }
        if (containsOnlyScalars(list)) {
            List<String> rendered = new ArrayList<>(list.size());
            for (Object item : list) {
                rendered.add(format(item));
            }
            return truncate(String.join("、", rendered), MAX_VALUE_CHARS);
        }
        List<String> previews = new ArrayList<>();
        for (Object item : list) {
            if (previews.size() >= MAX_LIST_PREVIEW_ITEMS) {
                break;
            }
            String preview = extractObjectPreview(item);
            if (preview != null) {
                previews.add(preview);
            }
        }
        String summary = "共 " + list.size() + " 项";
        if (!previews.isEmpty()) {
            summary += "（" + String.join("、", previews)
                    + (list.size() > previews.size() ? " 等" : "") + "）";
        }
        return truncate(sanitize(summary), MAX_VALUE_CHARS);
    }

    private static String formatMap(Map<?, ?> map) {
        if (map.isEmpty()) {
            return "无";
        }
        List<String> parts = new ArrayList<>();
        int totalVisible = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object val = entry.getValue();
            if (val == null || isSensitiveKey(key)) {
                continue;
            }
            totalVisible++;
            if (parts.size() < MAX_MAP_PREVIEW_ENTRIES) {
                parts.add(key + ": " + formatScalarOrCompact(val));
            }
        }
        if (parts.isEmpty()) {
            return "无";
        }
        String joined = String.join("；", parts);
        if (totalVisible > parts.size()) {
            joined += " 等 " + totalVisible + " 项";
        }
        return truncate(sanitize(joined), MAX_VALUE_CHARS);
    }

    private static String formatScalarOrCompact(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? "是" : "否";
        }
        if (value instanceof Number) {
            return String.valueOf(value);
        }
        if (value instanceof String text) {
            return truncate(sanitize(text), 60);
        }
        if (value instanceof List<?> list) {
            return "共 " + list.size() + " 项";
        }
        if (value instanceof Map<?, ?> nested) {
            return nested.isEmpty() ? "无" : "共 " + nested.size() + " 项字段";
        }
        return truncate(sanitize(String.valueOf(value)), 60);
    }

    private static String extractObjectPreview(Object item) {
        if (!(item instanceof Map<?, ?> map)) {
            return null;
        }
        for (String key : ITEM_LABEL_KEYS) {
            Object val = map.get(key);
            if (val instanceof String s && !s.isBlank()) {
                return truncate(sanitize(s.trim()), 40);
            }
            if (val instanceof Number) {
                return String.valueOf(val);
            }
        }
        return null;
    }

    private static boolean isSensitiveKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String s : SENSITIVE_KEYS) {
            if (lower.contains(s)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsOnlyScalars(List<?> list) {
        for (Object item : list) {
            if (item != null
                    && !(item instanceof Boolean)
                    && !(item instanceof Number)
                    && !(item instanceof String)) {
                return false;
            }
        }
        return true;
    }
}
