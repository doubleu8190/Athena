package com.athena.common;

import java.util.List;

public final class CommonUtils {

    private CommonUtils() {
    }

    public static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static boolean containsControlChar(String value) {
        return containsControlChar(value, false);
    }

    public static boolean containsControlChar(String value, boolean allowWhitespaceControls) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (allowWhitespaceControls && (cp == '\n' || cp == '\r' || cp == '\t')) {
                continue;
            }
            if (Character.getType(cp) == Character.CONTROL) {
                return true;
            }
        }
        return false;
    }

    public static <T> List<T> copyNullableList(List<T> source) {
        return source == null ? null : List.copyOf(source);
    }
}
