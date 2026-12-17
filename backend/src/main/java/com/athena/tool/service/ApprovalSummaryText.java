package com.athena.tool.service;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class ApprovalSummaryText {

    static final int MAX_VALUE_CHARS = 500;
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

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
            return map.isEmpty() ? "无" : formatJson(map);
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
        return formatJson(list);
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

    private static String formatJson(Object value) {
        try {
            String compact = JSON_MAPPER.writeValueAsString(value);
            return truncate(sanitize(compact), MAX_VALUE_CHARS);
        } catch (Exception e) {
            return truncate(sanitize(String.valueOf(value)), MAX_VALUE_CHARS);
        }
    }
}
