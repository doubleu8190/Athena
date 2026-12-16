package com.athena.common;

import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 严格 {@link JsonNode} PATCH 请求解析工具：提供白名单字段校验与无反射强类型读取。
 */
public final class StrictJsonNodes {

    private StrictJsonNodes() {
    }

    public static JsonNode requireObject(JsonNode node, String errorCode) {
        if (node == null || !node.isObject()) {
            throw invalid(errorCode);
        }
        return node;
    }

    public static JsonNode requireArray(JsonNode node, String errorCode) {
        if (node == null || !node.isArray()) {
            throw invalid(errorCode);
        }
        return node;
    }

    public static void validateAllowedFields(
            JsonNode body, Set<String> allowedFields, String errorCode) {
        requireObject(body, errorCode);
        Iterator<String> fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            if (!allowedFields.contains(fieldNames.next())) {
                throw invalid(errorCode);
            }
        }
    }

    public static void validateAllowedFields(
            JsonNode body,
            Set<String> allowedFields,
            Set<String> nullableFields,
            String errorCode) {
        requireObject(body, errorCode);
        Iterator<String> fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            String fieldName = fieldNames.next();
            if (!allowedFields.contains(fieldName)) {
                throw invalid(errorCode);
            }
            if (body.get(fieldName).isNull() && !nullableFields.contains(fieldName)) {
                throw invalid(errorCode);
            }
        }
    }

    public static String requireText(JsonNode node, String errorCode) {
        if (node == null || !node.isTextual()) {
            throw invalid(errorCode);
        }
        return node.textValue();
    }

    public static String optionalText(JsonNode node, String errorCode) {
        if (node == null || node.isNull()) {
            return null;
        }
        return requireText(node, errorCode);
    }

    public static boolean requireBoolean(JsonNode node, String errorCode) {
        if (node == null || !node.isBoolean()) {
            throw invalid(errorCode);
        }
        return node.booleanValue();
    }

    public static Boolean optionalBoolean(JsonNode node, String errorCode) {
        if (node == null || node.isNull()) {
            return null;
        }
        return requireBoolean(node, errorCode);
    }

    public static int requireInt(JsonNode node, String errorCode) {
        if (node == null || !node.isIntegralNumber()) {
            throw invalid(errorCode);
        }
        long longVal = node.asLong();
        if (longVal < Integer.MIN_VALUE || longVal > Integer.MAX_VALUE) {
            throw invalid(errorCode);
        }
        return (int) longVal;
    }

    public static Integer optionalInt(JsonNode node, String errorCode) {
        if (node == null || node.isNull()) {
            return null;
        }
        return requireInt(node, errorCode);
    }

    public static Double optionalDouble(JsonNode node, String errorCode) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isNumber()) {
            throw invalid(errorCode);
        }
        return node.asDouble();
    }

    public static List<String> readStringList(JsonNode node, String errorCode) {
        List<String> items = new ArrayList<>();
        for (JsonNode item : requireArray(node, errorCode)) {
            items.add(requireText(item, errorCode));
        }
        return items;
    }

    public static Map<String, String> readStringMap(JsonNode node, String errorCode) {
        Map<String, String> map = new LinkedHashMap<>();
        requireObject(node, errorCode)
                .properties()
                .forEach(entry -> map.put(entry.getKey(), requireText(entry.getValue(), errorCode)));
        return map;
    }

    public static Map<String, String> optionalStringMap(JsonNode node, String errorCode) {
        if (node == null || node.isNull()) {
            return null;
        }
        return readStringMap(node, errorCode);
    }

    private static DomainException invalid(String errorCode) {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
    }
}
