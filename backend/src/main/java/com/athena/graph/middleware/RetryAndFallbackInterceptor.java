package com.athena.graph.middleware;

import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.NodeOutcome;
import java.util.function.BiFunction;
import java.util.function.Predicate;

public final class RetryAndFallbackInterceptor implements NodeInterceptor {

    private final int maxRetries;
    private final long initialBackoffMillis;
    private final Predicate<RuntimeException> retryablePredicate;
    private final BiFunction<NodeInvocation, RuntimeException, NodeOutcome> fallback;

    public RetryAndFallbackInterceptor(
            int maxRetries,
            long initialBackoffMillis,
            Predicate<RuntimeException> retryablePredicate,
            BiFunction<NodeInvocation, RuntimeException, NodeOutcome> fallback) {
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoffMillis = Math.max(0L, initialBackoffMillis);
        this.retryablePredicate = retryablePredicate != null ? retryablePredicate : e -> true;
        this.fallback = fallback;
    }

    @Override
    public NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next) {
        RuntimeException lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                return next.proceed(invocation);
            } catch (GraphCancelledException | GraphLeaseLostException fatal) {
                throw fatal;
            } catch (RuntimeException e) {
                lastError = e;
                if (attempt >= maxRetries || !retryablePredicate.test(e)) {
                    break;
                }
                backoff(attempt);
            }
        }
        if (fallback != null && lastError != null) {
            return fallback.apply(invocation, lastError);
        }
        throw lastError;
    }

    private void backoff(int attempt) {
        if (initialBackoffMillis <= 0L) {
            return;
        }
        long delayMs = initialBackoffMillis * (1L << Math.min(attempt, 6));
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new GraphCancelledException("Interrupted during node retry backoff");
        }
    }
}
