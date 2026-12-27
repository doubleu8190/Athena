package com.athena.tool.runtime;

import com.athena.common.execution.ExecutionControl;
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

    public record RetryOptions(
            boolean allowRetry,
            boolean catchNonTransientExceptions,
            String transientErrorCode,
            String transientErrorMessage,
            String nonTransientExceptionCode,
            String nonTransientExceptionMessage) {}

    public ToolExecutionResult execute(RetryOptions options, RetryableInvocation invocation) {
        return execute(options, ExecutionControl.NONE, invocation);
    }

    public ToolExecutionResult execute(
            RetryOptions options,
            ExecutionControl control,
            RetryableInvocation invocation) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        ToolRetryPolicy policy = this.retryPolicy;
        RetrySpec spec = new RetrySpec(policy, options);
        int maxAttempts = options.allowRetry() ? 1 + policy.maxRetries() : 1;
        long deadlineNanos = nanoTimeSource.getAsLong() + policy.totalTimeoutMs() * 1_000_000L;
        AttemptBudget budget = new AttemptBudget(maxAttempts, deadlineNanos, effectiveControl);

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (isCancelled(effectiveControl)) {
                return cancelledResult(attempt + 1);
            }
            if (runSingleAttempt(spec, budget, attempt, invocation) instanceof AttemptOutcome.Terminal terminal) {
                return terminal.result();
            }
        }
        return withRetryMetadata(
                ToolExecutionResult.error(options.transientErrorCode(), options.transientErrorMessage()),
                maxAttempts,
                true);
    }

    private AttemptOutcome runSingleAttempt(
            RetrySpec spec,
            AttemptBudget budget,
            int attempt,
            RetryableInvocation invocation) {
        long remainingMs = Math.max(100L, (budget.deadlineNanos() - nanoTimeSource.getAsLong()) / 1_000_000L);
        try {
            ToolExecutionResult result = invocation.invoke(Duration.ofMillis(remainingMs));
            if (isCancelled(budget.control())) {
                return AttemptOutcome.terminal(cancelledResult(attempt + 1));
            }
            boolean transientErr = !result.success() && spec.policy().isTransientErrorCode(result.errorCode());
            if (result.success() || !shouldBackoffAndRetry(spec, budget, transientErr, attempt)) {
                return AttemptOutcome.terminal(withRetryMetadata(result, attempt + 1, transientErr));
            }
            return AttemptOutcome.Continue.INSTANCE;
        } catch (DomainException de) {
            if (isCancelled(budget.control())) {
                return AttemptOutcome.terminal(cancelledResult(attempt + 1));
            }
            boolean transientErr = spec.policy().isTransientException(de)
                    || spec.policy().isTransientErrorCode(de.getCode());
            if (!shouldBackoffAndRetry(spec, budget, transientErr, attempt)) {
                return AttemptOutcome.terminal(withRetryMetadata(
                        ToolExecutionResult.error(de.getCode(), spec.options().nonTransientExceptionMessage()),
                        attempt + 1,
                        transientErr));
            }
            return AttemptOutcome.Continue.INSTANCE;
        } catch (Exception ex) {
            if (isCancelled(budget.control())) {
                return AttemptOutcome.terminal(cancelledResult(attempt + 1));
            }
            return resolveUnexpectedException(spec, budget, attempt, ex);
        }
    }

    private static boolean isCancelled(ExecutionControl control) {
        return control.isCancelled() || Thread.currentThread().isInterrupted();
    }

    private static ToolExecutionResult cancelledResult(int attempts) {
        return withRetryMetadata(
                ToolExecutionResult.error("tool_cancelled", "工具调用已取消。"),
                attempts,
                false);
    }

    private AttemptOutcome resolveUnexpectedException(
            RetrySpec spec,
            AttemptBudget budget,
            int attempt,
            Exception ex) {
        boolean transientEx = spec.policy().isTransientException(ex);
        if (shouldBackoffAndRetry(spec, budget, transientEx, attempt)) {
            return AttemptOutcome.Continue.INSTANCE;
        }
        if (isCancelled(budget.control())) {
            return AttemptOutcome.terminal(cancelledResult(attempt + 1));
        }
        RetryOptions options = spec.options();
        if (transientEx) {
            return AttemptOutcome.terminal(withRetryMetadata(
                    ToolExecutionResult.error(options.transientErrorCode(), options.transientErrorMessage()),
                    attempt + 1,
                    true));
        }
        if (!options.catchNonTransientExceptions() && ex instanceof RuntimeException runtimeEx) {
            throw runtimeEx;
        }
        return AttemptOutcome.terminal(withRetryMetadata(
                ToolExecutionResult.error(
                        options.nonTransientExceptionCode(), options.nonTransientExceptionMessage()),
                attempt + 1,
                false));
    }

    private boolean shouldBackoffAndRetry(
            RetrySpec spec,
            AttemptBudget budget,
            boolean isTransient,
            int attempt) {
        long remainingMs = (budget.deadlineNanos() - nanoTimeSource.getAsLong()) / 1_000_000L;
        if (isCancelled(budget.control())
                || !spec.options().allowRetry()
                || !isTransient
                || attempt >= budget.maxAttempts() - 1
                || remainingMs <= 0L) {
            return false;
        }
        long backoffMs = spec.policy().computeBackoffMs(attempt, remainingMs);
        if (backoffMs >= remainingMs) {
            return false;
        }
        if (!sleepBackoff(backoffMs)) {
            return false;
        }
        return !isCancelled(budget.control())
                && (budget.deadlineNanos() - nanoTimeSource.getAsLong()) / 1_000_000L > 0L;
    }

    private sealed interface AttemptOutcome permits AttemptOutcome.Continue, AttemptOutcome.Terminal {

        record Continue() implements AttemptOutcome {
            private static final Continue INSTANCE = new Continue();
        }

        record Terminal(ToolExecutionResult result) implements AttemptOutcome {}

        static Terminal terminal(ToolExecutionResult result) {
            return new Terminal(result);
        }
    }

    private record RetrySpec(ToolRetryPolicy policy, RetryOptions options) {}

    private record AttemptBudget(
            int maxAttempts,
            long deadlineNanos,
            ExecutionControl control) {}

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
