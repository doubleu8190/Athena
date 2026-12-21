package com.athena.llm.client;

import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * 上层业务模块唯一依赖的统一 LLM 调用门面接口。
 */
public interface LlmClient {

    Duration getCancelPollInterval();

    LlmCompleteResult complete(RuntimeModelProfile runtime, LlmRequest request);

    default LlmStreamResult stream(
            RuntimeModelProfile runtime, LlmRequest request, LlmStreamListener listener) {
        return stream(runtime, request, listener, null, getCancelPollInterval());
    }

    LlmStreamResult stream(
            RuntimeModelProfile runtime,
            LlmRequest request,
            LlmStreamListener listener,
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval);
}
