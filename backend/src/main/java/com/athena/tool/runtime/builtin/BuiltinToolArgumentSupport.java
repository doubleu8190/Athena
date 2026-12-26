package com.athena.tool.runtime.builtin;

import java.util.Map;

final class BuiltinToolArgumentSupport {

    private BuiltinToolArgumentSupport() {
    }

    static Long parseBoundedLong(Object rawValue, Long defaultValue, long min, long max) {
        if (rawValue == null) {
            return defaultValue;
        }
        if (!(rawValue instanceof Number numberValue) || rawValue instanceof Double || rawValue instanceof Float) {
            throw new IllegalArgumentException("invalid_number");
        }
        long parsedValue = numberValue.longValue();
        if (parsedValue < min || parsedValue > max) {
            throw new IllegalArgumentException("out_of_bounds");
        }
        return parsedValue;
    }

    static int parseBoundedInt(Object rawValue, int defaultValue, int min, int max) {
        return parseBoundedLong(rawValue, (long) defaultValue, min, max).intValue();
    }

    static String optionalString(Map<String, Object> arguments, String key, String defaultValue) {
        return arguments.get(key) instanceof String value ? value : defaultValue;
    }

    static Boolean optionalBoolean(Map<String, Object> arguments, String key, Boolean defaultValue) {
        return arguments.get(key) instanceof Boolean value ? value : defaultValue;
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
