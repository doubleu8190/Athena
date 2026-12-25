package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record Command(Map<String, Object> update, String gotoTarget, GraphScope scope)
        implements NodeOutcome {

    public Command {
        update = update == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(update));
        Objects.requireNonNull(scope, "scope");
    }

    public static Command gotoNode(String gotoTarget, Map<String, Object> update) {
        return new Command(update, gotoTarget, GraphScope.CURRENT);
    }

    public static Command gotoParent(String gotoTarget, Map<String, Object> update) {
        return new Command(update, gotoTarget, GraphScope.PARENT);
    }
}
