package com.athena.common.policy;

import java.time.Duration;

public record ExecutionBudget(
        int maxSupersteps,
        int maxFanOut,
        int maxTokens,
        Duration nodeTimeout) {

    public static final int DEFAULT_MAX_SUPERSTEPS = 64;
    public static final int DEFAULT_MAX_FAN_OUT = 32;
    public static final Duration DEFAULT_NODE_TIMEOUT = Duration.ofMinutes(2);
    public static final ExecutionBudget DEFAULT = new ExecutionBudget(
            DEFAULT_MAX_SUPERSTEPS,
            DEFAULT_MAX_FAN_OUT,
            0,
            DEFAULT_NODE_TIMEOUT);

    public ExecutionBudget {
        if (maxSupersteps < 1) {
            throw new IllegalArgumentException("maxSupersteps must be >= 1");
        }
        if (maxFanOut < 1) {
            throw new IllegalArgumentException("maxFanOut must be >= 1");
        }
        if (nodeTimeout == null || nodeTimeout.isNegative() || nodeTimeout.isZero()) {
            throw new IllegalArgumentException("nodeTimeout must be positive");
        }
        maxTokens = Math.max(0, maxTokens);
    }

    public static ExecutionBudget defaults() {
        return DEFAULT;
    }

    public ExecutionBudget intersect(ExecutionBudget other) {
        if (other == null) {
            return this;
        }
        Duration effectiveTimeout = this.nodeTimeout.compareTo(other.nodeTimeout) <= 0
                ? this.nodeTimeout
                : other.nodeTimeout;
        return new ExecutionBudget(
                Math.min(this.maxSupersteps, other.maxSupersteps),
                Math.min(this.maxFanOut, other.maxFanOut),
                intersectPositiveLimit(this.maxTokens, other.maxTokens),
                effectiveTimeout);
    }

    public ExecutionBudget withMaxSupersteps(int maxSupersteps) {
        return new ExecutionBudget(maxSupersteps, maxFanOut, maxTokens, nodeTimeout);
    }

    public ExecutionBudget withMaxFanOut(int maxFanOut) {
        return new ExecutionBudget(maxSupersteps, maxFanOut, maxTokens, nodeTimeout);
    }

    public ExecutionBudget withMaxTokens(int maxTokens) {
        return new ExecutionBudget(maxSupersteps, maxFanOut, maxTokens, nodeTimeout);
    }

    public ExecutionBudget withNodeTimeout(Duration nodeTimeout) {
        return new ExecutionBudget(maxSupersteps, maxFanOut, maxTokens, nodeTimeout);
    }

    private static int intersectPositiveLimit(int first, int second) {
        if (first <= 0) {
            return Math.max(0, second);
        }
        if (second <= 0) {
            return first;
        }
        return Math.min(first, second);
    }
}
