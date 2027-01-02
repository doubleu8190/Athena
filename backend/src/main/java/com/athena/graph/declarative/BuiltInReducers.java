package com.athena.graph.declarative;

import com.athena.graph.core.BarrierChannel;
import com.athena.graph.core.Channel;
import com.athena.graph.core.EphemeralChannel;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.ReducerChannel;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class BuiltInReducers {

    public static final Set<String> SUPPORTED_REDUCERS = Set.of(
            "append_history",
            "append_list",
            "merge_map",
            "sum_usage",
            "set_union",
            "int_sum");

    private BuiltInReducers() {
    }

    public static List<String> reducerNames() {
        return List.of("append_history", "append_list", "merge_map", "sum_usage", "set_union", "int_sum");
    }

    public static Channel<?, ?> buildChannel(String name, ChannelSpec spec) {
        int schemaVersion = spec.schemaVersion() == null || spec.schemaVersion() < 1 ? 1 : spec.schemaVersion();
        String type = spec.type() == null ? "last_value" : spec.type().trim().toLowerCase();
        String codecId = JacksonJsonStateCodec.defaultCodecId(Object.class);
        return switch (type) {
            case "last_value" -> new LastValueChannel<>(name, schemaVersion, Object.class, codecId, null);
            case "ephemeral" -> new EphemeralChannel<>(
                    name, schemaVersion, Object.class, codecId, "list".equalsIgnoreCase(spec.mode()));
            case "barrier" -> new BarrierChannel(
                    name,
                    schemaVersion,
                    spec.waitFor() == null ? Set.of() : Set.copyOf(spec.waitFor()));
            case "reducer" -> buildReducerChannel(name, schemaVersion, spec.reducer());
            default -> throw new IllegalArgumentException("Unsupported channel type: " + type);
        };
    }

    private static Channel<?, ?> buildReducerChannel(String name, int schemaVersion, String reducerName) {
        String key = reducerName == null ? "append_list" : reducerName.trim().toLowerCase();
        String mapCodec = JacksonJsonStateCodec.defaultCodecId(Map.class);
        String listCodec = JacksonJsonStateCodec.LIST_CODEC_PREFIX + Object.class.getName();
        return switch (key) {
            case "append_history", "append_list" -> new ReducerChannel<List<Object>, Object>(
                    name, schemaVersion, listClass(), Object.class, listCodec, List::of, BuiltInReducers::appendList);
            case "merge_map" -> new ReducerChannel<Map<String, Object>, Object>(
                    name, schemaVersion, mapClass(), Object.class, mapCodec, LinkedHashMap::new, BuiltInReducers::mergeMap);
            case "sum_usage" -> new ReducerChannel<Map<String, Object>, Object>(
                    name, schemaVersion, mapClass(), Object.class, mapCodec, LinkedHashMap::new, BuiltInReducers::sumUsage);
            case "set_union" -> new ReducerChannel<List<Object>, Object>(
                    name, schemaVersion, listClass(), Object.class, listCodec, List::of, BuiltInReducers::setUnion);
            case "int_sum" -> new ReducerChannel<Integer, Object>(
                    name,
                    schemaVersion,
                    Integer.class,
                    Object.class,
                    JacksonJsonStateCodec.defaultCodecId(Integer.class),
                    () -> 0,
                    BuiltInReducers::intSum);
            default -> throw new IllegalArgumentException("Unsupported reducer: " + key);
        };
    }

    private static List<Object> appendList(List<Object> current, Object delta) {
        List<Object> next = new ArrayList<>();
        if (current != null) {
            next.addAll(current);
        }
        if (delta instanceof List<?> list) {
            next.addAll(list);
        } else if (delta != null) {
            next.add(delta);
        }
        return next;
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> mapClass() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }

    @SuppressWarnings("unchecked")
    private static Class<List<Object>> listClass() {
        return (Class<List<Object>>) (Class<?>) List.class;
    }

    private static Map<String, Object> mergeMap(Map<String, Object> current, Object delta) {
        Map<String, Object> next = new LinkedHashMap<>();
        if (current != null) {
            next.putAll(current);
        }
        if (delta instanceof Map<?, ?> map) {
            map.forEach((k, v) -> next.put(String.valueOf(k), v));
        }
        return next;
    }

    private static Map<String, Object> sumUsage(Map<String, Object> current, Object delta) {
        Map<String, Object> next = new LinkedHashMap<>();
        if (current != null) {
            next.putAll(current);
        }
        if (delta instanceof Map<?, ?> map) {
            map.forEach((k, v) -> accumulateUsageEntry(next, String.valueOf(k), v));
        }
        return next;
    }

    private static void accumulateUsageEntry(Map<String, Object> next, String key, Object value) {
        if (!(value instanceof Number num)) {
            next.put(key, value);
            return;
        }
        Object existing = next.get(key);
        long base = existing instanceof Number prev ? prev.longValue() : 0L;
        next.put(key, base + num.longValue());
    }

    private static List<Object> setUnion(List<Object> current, Object delta) {
        LinkedHashSet<Object> union = new LinkedHashSet<>();
        if (current != null) {
            union.addAll(current);
        }
        if (delta instanceof List<?> list) {
            union.addAll(list);
        } else if (delta != null) {
            union.add(delta);
        }
        return new ArrayList<>(union);
    }

    private static Integer intSum(Integer current, Object delta) {
        int base = current == null ? 0 : current;
        if (delta instanceof Number num) {
            return base + num.intValue();
        }
        return base;
    }
}
