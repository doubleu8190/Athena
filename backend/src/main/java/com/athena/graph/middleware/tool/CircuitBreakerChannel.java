package com.athena.graph.middleware.tool;

import com.athena.config.JacksonConfig;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.ReducerChannel;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class CircuitBreakerChannel {

    public static final String DEFAULT_NAME = "circuit_breaker_state";
    private static final ObjectMapper MAPPER = JacksonConfig.sharedJsonMapper();

    private CircuitBreakerChannel() {
    }

    public static ReducerChannel<CircuitBreakerState, Object> create() {
        return create(DEFAULT_NAME);
    }

    public static ReducerChannel<CircuitBreakerState, Object> create(String name) {
        Objects.requireNonNull(name, "name");
        return new ReducerChannel<>(
                name,
                1,
                CircuitBreakerState.class,
                CircuitBreakerDelta.class,
                JacksonJsonStateCodec.defaultCodecId(CircuitBreakerState.class),
                CircuitBreakerState::empty,
                CircuitBreakerChannel::reduceOne);
    }

    private static CircuitBreakerState reduceOne(CircuitBreakerState current, Object raw) {
        CircuitBreakerState base = current == null ? CircuitBreakerState.empty() : current;
        CircuitBreakerDelta delta = coerce(raw);
        if (delta == null) {
            return base;
        }
        if (delta.resetAll()) {
            return CircuitBreakerState.empty();
        }
        Map<String, Integer> sameArgs = new LinkedHashMap<>(base.sameArgsFailures());
        Map<String, Integer> sameTool = new LinkedHashMap<>(base.sameToolFailures());
        if (delta.success()) {
            if (!delta.argsKey().isBlank()) {
                sameArgs.remove(delta.argsKey());
            }
            if (!delta.toolKey().isBlank()) {
                sameTool.remove(delta.toolKey());
            }
            return new CircuitBreakerState(sameArgs, sameTool);
        }
        if (!delta.argsKey().isBlank()) {
            sameArgs.merge(delta.argsKey(), 1, Integer::sum);
        }
        if (!delta.toolKey().isBlank()) {
            sameTool.merge(delta.toolKey(), 1, Integer::sum);
        }
        return new CircuitBreakerState(sameArgs, sameTool);
    }

    private static CircuitBreakerDelta coerce(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof CircuitBreakerDelta delta) {
            return delta;
        }
        if (raw instanceof Map<?, ?>) {
            return MAPPER.convertValue(raw, CircuitBreakerDelta.class);
        }
        return null;
    }
}
