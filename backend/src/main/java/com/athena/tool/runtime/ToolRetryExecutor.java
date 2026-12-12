package com.athena.tool.runtime;

import com.athena.config.AthenaProperties;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.web.DomainException;
import java.time.Duration;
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

    @Autowired
    public ToolRetryExecutor(AthenaProperties athenaProperties) {
        this.retryPolicy = ToolRetryPolicy.from(athenaProperties);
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
        long deadlineNanos = System.nanoTime() + policy.totalTimeoutMs() * 1_000_000L;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            long remainingBeforeMs = Math.max(100L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
            Duration remainingTimeout = Duration.ofMillis(remainingBeforeMs);
            try {
                ToolExecutionResult result = invocation.invoke(remainingTimeout);
                if (result.success()) {
                    return withRetryMetadata(result, attempt + 1, false);
                }
                boolean transientErr = policy.isTransientErrorCode(result.errorCode());
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientErr && attempt < maxAttempts - 1 && remainingMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, remainingMs);
                    if (!sleepBackoff(backoffMs)) {
                        return withRetryMetadata(result, attempt + 1, true);
                    }
                    continue;
                }
                return withRetryMetadata(result, attempt + 1, transientErr);
            } catch (DomainException de) {
                boolean transientErr =
                        policy.isTransientException(de) || policy.isTransientErrorCode(de.getCode());
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientErr && attempt < maxAttempts - 1 && remainingMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, remainingMs);
                    if (!sleepBackoff(backoffMs)) {
                        return withRetryMetadata(
                                ToolExecutionResult.error(de.getCode(), nonTransientExceptionMessage),
                                attempt + 1,
                                true);
                    }
                    continue;
                }
                return withRetryMetadata(
                        ToolExecutionResult.error(de.getCode(), nonTransientExceptionMessage),
                        attempt + 1,
                        transientErr);
            } catch (Exception ex) {
                boolean transientEx = policy.isTransientException(ex);
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (allowRetry && transientEx && attempt < maxAttempts - 1 && remainingMs > 0L) {
                    long backoffMs = policy.computeBackoffMs(attempt, remainingMs);
                    if (sleepBackoff(backoffMs)) {
                        continue;
                    }
                }
                if (transientEx) {
                    return withRetryMetadata(
                            ToolExecutionResult.error(transientErrorCode, transientErrorMessage),
                            attempt + 1,
                            true);
                }
                if (!catchNonTransientExceptions && ex instanceof RuntimeException runtimeEx) {
                    throw runtimeEx;
                }
                return withRetryMetadata(
                        ToolExecutionResult.error(nonTransientExceptionCode, nonTransientExceptionMessage),
                        attempt + 1,
                        false);
            }
        }
        return withRetryMetadata(
                ToolExecutionResult.error(transientErrorCode, transientErrorMessage),
                maxAttempts,
                true);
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
