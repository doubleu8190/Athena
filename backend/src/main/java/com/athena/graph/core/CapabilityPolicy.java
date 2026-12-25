package com.athena.graph.core;

import java.time.Duration;
import java.util.Set;

public record CapabilityPolicy(
        int maxSupersteps, int maxFanOut, Duration nodeTimeout, Set<String> allowedTargets) {

    public CapabilityPolicy {
        if (maxSupersteps < 1) {
            throw new IllegalArgumentException("maxSupersteps must be >= 1");
        }
        if (maxFanOut < 1) {
            throw new IllegalArgumentException("maxFanOut must be >= 1");
        }
        if (nodeTimeout == null || nodeTimeout.isNegative() || nodeTimeout.isZero()) {
            throw new IllegalArgumentException("nodeTimeout must be positive");
        }
        allowedTargets = allowedTargets == null ? Set.of() : Set.copyOf(allowedTargets);
    }

    public static CapabilityPolicy defaults() {
        return new CapabilityPolicy(64, 32, Duration.ofMinutes(2), Set.of());
    }
}
