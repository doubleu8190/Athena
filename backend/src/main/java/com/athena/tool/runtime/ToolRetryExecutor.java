package com.athena.tool.runtime;

import com.athena.config.AthenaProperties;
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

    private record AttemptOutcome(ToolExecutionResult terminalResult, boolean shouldRetry) {
        static AttemptOutcome done(ToolExecutionResult result) {
            return new AttemptOutcome(result, false);
        }

        static AttemptOutcome retry() {
            return new AttemptOutcome(null, true);
        }
    }

    private volatile ToolRetryPolicy retryPolicy;
    private volatile Sleeper sleeper = Thread::sleep;
    private volatile LongSupplier nanoTimeSource = System::nanoTime;

    @Autowired
    public ToolRetryExecutor(ToolProperties toolProperties) {
        this.retryPolicy = ToolRetryPolicy.from(toolProperties);
    }

    public ToolRetryExecutor(AthenaProperties athenaProperties) {
        this(athenaProperties != null ? athenaProperties.getTool() : null);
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
            AttemptOutcome outcome = runSingleAttempt(
                    policy,
                    attempt,
                    maxAttempts,
                    deadlineNanos,
                    allowRetry,
                    catchNonTransientExceptions,
                    transientErrorCode,
                    transientErrorMessage,
                    nonTransientExceptionCode,
                    nonTransientExceptionMessage,
                    invocation);
            if (!outcome.shouldRetry()) {
                return outcome.terminalResult();
            }
        }
        return withRetryMetadata(
                ToolExecutionResult.error(transientErrorCode, transientErrorMessage),
                maxAttempts,
                true);
    }

    private AttemptOutcome runSingleAttempt(
            ToolRetryPolicy policy,
            int attempt,
            int maxAttempts,
            long deadlineNanos,
            boolean allowRetry,
            boolean catchNonTransientExceptions,
            String transientErrorCode,
            String transientErrorMessage,
            String nonTransientExceptionCode,
            String nonTransientExceptionMessage,
            RetryableInvocation invocation) {
        long remainingBeforeMs = Math.max(100L, (deadlineNanos - nanoTimeSource.getAsLong()) / 1_000_000L);
        Duration remainingTimeout = Duration.ofMillis(remainingBeforeMs);
        try {
            ToolExecutionResult result = invocation.invoke(remainingTimeout);
            return handleReturnedResult(policy, result, attempt, maxAttempts, deadlineNanos, allowRetry);
        } catch (DomainException de) {
            return handleDomainException(
                    policy, de, attempt, maxAttempts, deadlineNanos, allowRetry, nonTransientExceptionMessage);
        } catch (Exception ex) {
            return handleUnexpectedException(
                    policy,
                    ex,
                    attempt,
                    maxAttempts,
                    deadlineNanos,
                    allowRetry,
                    catchNonTransientExceptions,
                    transientErrorCode,
                    transientErrorMessage,
                    nonTransientExceptionCode,
                    nonTransientExceptionMessage);
        }
    }

    private AttemptOutcome handleReturnedResult(
            ToolRetryPolicy policy,
            ToolExecutionResult result,
            int attempt,
            int maxAttempts,
            long deadlineNanos,
            boolean allowRetry) {
        if (result.success()) {
            return AttemptOutcome.done(withRetryMetadata(result, attempt + 1, false));
        }
        boolean transientErr = policy.isTransientErrorCode(result.errorCode());
        if (shouldBackoffAndRetry(policy, allowRetry, transientErr, attempt, maxAttempts, deadlineNanos)) {
            return AttemptOutcome.retry();
        }
        return AttemptOutcome.done(withRetryMetadata(result, attempt + 1, transientErr));
    }

    private AttemptOutcome handleDomainException(
            ToolRetryPolicy policy,
            DomainException de,
            int attempt,
            int maxAttempts,
            long deadlineNanos,
            boolean allowRetry,
            String nonTransientExceptionMessage) {
        boolean transientErr = policy.isTransientException(de)
                || policy.isTransientErrorCode(de.getCode());
        if (shouldBackoffAndRetry(policy, allowRetry, transientErr, attempt, maxAttempts, deadlineNanos)) {
            return AttemptOutcome.retry();
        }
        return AttemptOutcome.done(
                withRetryMetadata(
                        ToolExecutionResult.error(de.getCode(), nonTransientExceptionMessage),
                        attempt + 1,
                        transientErr));
    }

    private AttemptOutcome handleUnexpectedException(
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
            return AttemptOutcome.retry();
        }
        if (transientEx) {
            return AttemptOutcome.done(
                    withRetryMetadata(
                            ToolExecutionResult.error(transientErrorCode, transientErrorMessage),
                            attempt + 1,
                            true));
        }
        if (!catchNonTransientExceptions && ex instanceof RuntimeException runtimeEx) {
            throw runtimeEx;
        }
        return AttemptOutcome.done(
                withRetryMetadata(
                        ToolExecutionResult.error(nonTransientExceptionCode, nonTransientExceptionMessage),
                        attempt + 1,
                        false));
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
