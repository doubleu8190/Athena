package com.athena.llm.provider.protocol;

import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.ProviderAuthScheme;
import java.time.Duration;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 通信协议适配器 SPI：负责中性 LlmRequest 与具体协议报文、流式 SSE 的双向转换，不耦合具体供应商驱动。
 */
public interface LlmProtocolAdapter {

        LlmProtocol protocol();

        LlmCompleteResult complete(
                        RuntimeModelProfile runtime,
                        LlmRequest request,
                        ProviderAuthScheme authScheme,
                        Map<String, String> extraHeaders,
                        int timeoutSeconds);

        LlmStreamResult stream(
                        RuntimeModelProfile runtime,
                        LlmRequest request,
                        LlmStreamListener listener,
                        ProviderAuthScheme authScheme,
                        Map<String, String> extraHeaders,
                        int readTimeoutSeconds,
                        int totalTimeoutSeconds,
                        BooleanSupplier cancellationCheck,
                        Duration cancelPollInterval);
}
