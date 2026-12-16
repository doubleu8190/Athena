package com.athena.tool.runtime;

import com.athena.config.properties.ToolProperties;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 统一工具调用重试执行器：封装超时预算、瞬态错误判定、指数退避与观测性元数据注入。
 */
@Component
public class ToolRetryExecutor {

    @FunctionalInterface
    public interface RetryableInvocation {
        ToolExecutionResult invoke(Duration remainingTimeout) throws Exception;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private volatile ToolRetryPolicy retryPolicy;
    private volatile Sleeper sleeper = Thread::sleep;
    private volatile LongSupplier nanoTimeSource = System::nanoTime;

    @Autowired
    public ToolRetryExecutor(ToolProperties toolProperties) {
        this.retryPolicy = ToolRetryPolicy.from(toolProperties);
    }

    public ToolRetryPolicy getRetryPolicy() {
        return retryPolicy;
    }

    void setRetryPolicyForTest(ToolRetryPolicy retryPolicy) {
        this.retryPolicy = retryPolicy != null ? retryPolicy : ToolRetryPolicy.defaults();
    }

    void setSleeperForTest(Sleeper sleeper) {
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
    }

    void setNanoTimeSourceForTest(LongSupplier nanoTimeSource) {
        this.nanoTimeSource = nanoTimeSource != null ? nanoTimeSource : System::nanoTime;
    }

    public ToolExecutionResult execute(
            boolean allowRetry,
            boolean catchNonTransientExceptions,
            String transientErrorCode,
            String transientErrorMessage,
            String nonTransientExceptionCode,
            String nonTransientExceptionMessage,
            RetryableInvocation invocation) {
        ToolRetryPolicy policy = this.retryPolicy;
        int maxAttempts = allowRetry ? 1 + policy.maxRetries() : 1;
        long deadlineNanos = nanoTimeSource.getAsLong() + policy.totalTimeoutMs() * 1_000_000L;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            long remainingMs = Math.max(100L, (deadlineNanos - nanoTimeSource.getAsLong()) / 1_000_000L);
            ToolExecutionResult terminal = null;
            try {
                ToolExecutionResult result = invocation.invoke(Duration.ofMillis(remainingMs));
                boolean transientErr = !result.success() && policy.isTransientErrorCode(result.errorCode());
                if (result.success() || !shouldBackoffAndRetry(policy, allowRetry, transientErr, attempt, maxAttempts, deadlineNanos)) {
                    terminal = withRetryMetadata(result, attempt + 1, transientErr);
                }
            } catch (DomainException de) {
                boolean transientErr = policy.isTransientException(de) || policy.isTransientErrorCode(de.getCode());
                if (!shouldBackoffAndRetry(policy, allowRetry, transientErr, attempt, maxAttempts, deadlineNanos)) {
                    terminal = withRetryMetadata(ToolExecutionResult.error(de.getCode(), nonTransientExceptionMessage), attempt + 1, transientErr);
                }
            } catch (Exception ex) {
                terminal = resolveUnexpectedException(
                        policy, ex, attempt, maxAttempts, deadlineNanos, allowRetry,
                        catchNonTransientExceptions, transientErrorCode, transientErrorMessage,
                        nonTransientExceptionCode, nonTransientExceptionMessage);
            }
            if (terminal != null) {
                return terminal;
            }
        }
        return withRetryMetadata(ToolExecutionResult.error(transientErrorCode, transientErrorMessage), maxAttempts, true);
    }

    private ToolExecutionResult resolveUnexpectedException(
            ToolRetryPolicy policy,
            Exception ex,
            int attempt,
            int maxAttempts,
            long deadlineNanos,
            boolean allowRetry,
            boolean catchNonTransientExceptions,
            String transientErrorCode,
            String transientErrorMessage,
            String nonTransientExceptionCode,
            String nonTransientExceptionMessage) {
        boolean transientEx = policy.isTransientException(ex);
        if (shouldBackoffAndRetry(policy, allowRetry, transientEx, attempt, maxAttempts, deadlineNanos)) {
            return null;
        }
        if (transientEx) {
            return withRetryMetadata(ToolExecutionResult.error(transientErrorCode, transientErrorMessage), attempt + 1, true);
        }
        if (!catchNonTransientExceptions && ex instanceof RuntimeException runtimeEx) {
            throw runtimeEx;
        }
        return withRetryMetadata(ToolExecutionResult.error(nonTransientExceptionCode, nonTransientExceptionMessage), attempt + 1, false);
    }

    private boolean shouldBackoffAndRetry(
            ToolRetryPolicy policy,
            boolean allowRetry,
            boolean isTransient,
            int attempt,
            int maxAttempts,
            long deadlineNanos) {
        long remainingMs = (deadlineNanos - nanoTimeSource.getAsLong()) / 1_000_000L;
        if (!allowRetry || !isTransient || attempt >= maxAttempts - 1 || remainingMs <= 0L) {
            return false;
        }
        long backoffMs = policy.computeBackoffMs(attempt, remainingMs);
        if (backoffMs >= remainingMs) {
            return false;
        }
        if (!sleepBackoff(backoffMs)) {
            return false;
        }
        return (deadlineNanos - nanoTimeSource.getAsLong()) / 1_000_000L > 0L;
    }

    private boolean sleepBackoff(long millis) {
        if (millis <= 0L) {
            return true;
        }
        try {
            sleeper.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static ToolExecutionResult withRetryMetadata(
            ToolExecutionResult result, int attempts, boolean retryable) {
        return new ToolExecutionResult(
                result.success(),
                result.outputText(),
                result.errorCode(),
                ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                        result.outcome(), attempts, retryable, false),
                result.mocked());
    }
}
