package com.athena.llm.client;

import com.athena.config.properties.LlmProperties;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.LlmProviderDriver;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.provider.ProviderAuthScheme;
import com.athena.llm.provider.protocol.LlmProtocolAdapter;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

/**
 * 统一 LLM 调用门面：负责流式前置校验、超时解析、模型级限流、驱动认证与扩展头装配及协议分发。
 */
@Primary
@Service
public class LlmGatewayService implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmGatewayService.class);

    private final Map<LlmProtocol, LlmProtocolAdapter> adaptersByProtocol;
    private final LlmProviderDriverRegistry driverRegistry;
    private final Duration cancelPollInterval;
    private final int defaultMaxConcurrentPerModel;
    private final int defaultMaxRpmPerModel;
    private final LlmRateLimiter rateLimiter;

    @Autowired
    public LlmGatewayService(
            List<LlmProtocolAdapter> adapters,
            LlmProviderDriverRegistry driverRegistry,
            LlmProperties llmProperties,
            LlmRateLimiter rateLimiter) {
        Map<LlmProtocol, LlmProtocolAdapter> map = new EnumMap<>(LlmProtocol.class);
        if (adapters != null) {
            for (LlmProtocolAdapter adapter : adapters) {
                if (adapter != null && adapter.protocol() != null) {
                    map.put(adapter.protocol(), adapter);
                }
            }
        }
        this.adaptersByProtocol = Map.copyOf(map);
        this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry must not be null");
        LlmProperties effective = llmProperties != null ? llmProperties : LlmProperties.defaults();
        this.cancelPollInterval = effective.resolveCancelPollInterval();
        this.defaultMaxConcurrentPerModel = effective.maxConcurrentPerModel();
        this.defaultMaxRpmPerModel = effective.maxRpmPerModel();
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
    }

    @Override
    public Duration getCancelPollInterval() {
        return cancelPollInterval;
    }

    @Override
    public LlmCompleteResult complete(RuntimeModelProfile runtime, LlmRequest request) {
        LlmProtocol protocol = resolveProtocol(runtime);
        LlmProviderDriver driver = resolveDriver(runtime);
        LlmProtocolAdapter adapter = resolveAdapter(protocol);
        ProviderAuthScheme authScheme = driver.resolveAuthScheme(protocol);
        Map<String, String> extraHeaders = safeExtraHeaders(driver.buildExtraHeaders(runtime, request));
        int timeoutSec = resolveCompleteTimeoutSeconds(runtime, request);

        try (LlmRateLimiter.Permit ignored =
                rateLimiter.acquire(buildAcquireRequest(runtime, true, null))) {
            return adapter.complete(runtime, request, authScheme, extraHeaders, timeoutSec);
        } catch (LlmClientException ex) {
            logGatewayError("complete", runtime, protocol, ex);
            throw ex;
        }
    }

    @Override
    public LlmStreamResult stream(
            RuntimeModelProfile runtime,
            LlmRequest request,
            LlmStreamListener listener,
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval) {
        validateStreamPreconditions(runtime, cancellationCheck);
        LlmProtocol protocol = resolveProtocol(runtime);
        LlmProviderDriver driver = resolveDriver(runtime);
        LlmProtocolAdapter adapter = resolveAdapter(protocol);
        ProviderAuthScheme authScheme = driver.resolveAuthScheme(protocol);
        Map<String, String> extraHeaders = safeExtraHeaders(driver.buildExtraHeaders(runtime, request));

        int totalTimeoutSec = resolveStreamTotalTimeoutSeconds(runtime, request);
        int readTimeoutSec = resolveStreamReadTimeoutSeconds(runtime, request, totalTimeoutSec);
        Duration effectivePoll =
                requestedCancelPollInterval != null ? requestedCancelPollInterval : cancelPollInterval;

        try (LlmRateLimiter.Permit ignored =
                rateLimiter.acquire(buildAcquireRequest(runtime, false, cancellationCheck))) {
            if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
                throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
            }
            return adapter.stream(
                    runtime,
                    request,
                    listener,
                    authScheme,
                    extraHeaders,
                    readTimeoutSec,
                    totalTimeoutSec,
                    cancellationCheck,
                    effectivePoll);
        } catch (LlmClientException ex) {
            logGatewayError("stream", runtime, protocol, ex);
            throw ex;
        }
    }

    LlmRateLimiter.AcquireRequest buildAcquireRequest(
            RuntimeModelProfile profile, boolean background, BooleanSupplier cancellationCheck) {
        String bucketKey = LlmRateLimiter.profileBucketKey(
                profile.id(), normalizeBaseUrl(profile.baseUrl()), profile.model());
        int maxConcurrency = profile.maxConcurrency() > 0
                ? profile.maxConcurrency()
                : defaultMaxConcurrentPerModel;
        int maxRpm = profile.maxRpm() != null ? profile.maxRpm() : defaultMaxRpmPerModel;
        return new LlmRateLimiter.AcquireRequest(
                bucketKey, maxConcurrency, maxRpm, background, cancellationCheck);
    }

    private LlmProviderDriver resolveDriver(RuntimeModelProfile runtime) {
        String driverKey = runtime != null ? runtime.driverKey() : null;
        return driverRegistry
                .findByKey(driverKey)
                .orElseThrow(() -> new LlmClientException(
                        "llm_provider_error", "Unregistered LLM provider driver: " + driverKey));
    }

    private LlmProtocolAdapter resolveAdapter(LlmProtocol protocol) {
        LlmProtocolAdapter adapter = adaptersByProtocol.get(protocol);
        if (adapter == null) {
            throw new LlmClientException(
                    "llm_protocol_error", "No protocol adapter registered for: " + protocol);
        }
        return adapter;
    }

    private static LlmProtocol resolveProtocol(RuntimeModelProfile runtime) {
        if (runtime == null || runtime.protocol() == null) {
            throw new LlmClientException("llm_protocol_error", "Missing LLM protocol in runtime profile");
        }
        return runtime.protocol();
    }

    private static void validateStreamPreconditions(
            RuntimeModelProfile runtime, BooleanSupplier cancellationCheck) {
        if (runtime == null || !runtime.supportsStream()) {
            throw new LlmClientException(
                    "llm_capability_error", "Model profile does not support streaming");
        }
        if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
    }

    private static Map<String, String> safeExtraHeaders(Map<String, String> headers) {
        return headers != null ? headers : Map.of();
    }

    private static void logGatewayError(
            String mode, RuntimeModelProfile runtime, LlmProtocol protocol, LlmClientException ex) {
        log.warn(
                "llm_gateway_call_failed mode={} providerId={} driverKey={} protocol={} modelProfileId={} errorCode={} statusCode={} upstreamRequestId={}",
                mode,
                runtime != null ? runtime.providerId() : null,
                runtime != null ? runtime.driverKey() : null,
                protocol != null ? protocol.value() : null,
                runtime != null ? runtime.id() : null,
                ex.getErrorCode(),
                ex.getStatusCode(),
                ex.getUpstreamRequestId());
    }

    static int resolveCompleteTimeoutSeconds(RuntimeModelProfile runtime, LlmRequest request) {
        return clampPositiveTimeout(
                request.timeoutSeconds(), runtime.requestTimeoutSeconds(), profileTimeoutCap(runtime));
    }

    static int resolveStreamTotalTimeoutSeconds(RuntimeModelProfile runtime, LlmRequest request) {
        int cap = profileTimeoutCap(runtime);
        Integer override = isPositive(request.totalTimeoutSeconds())
                ? request.totalTimeoutSeconds()
                : request.timeoutSeconds();
        return isPositive(override) ? Math.min(override, cap) : cap;
    }

    static int resolveStreamReadTimeoutSeconds(
            RuntimeModelProfile runtime, LlmRequest request, int totalTimeoutSec) {
        int base = runtime.requestTimeoutSeconds();
        int readTimeoutSec = isPositive(request.timeoutSeconds())
                ? Math.min(base, request.timeoutSeconds())
                : base;
        return Math.max(1, Math.min(readTimeoutSec, totalTimeoutSec));
    }

    private static int profileTimeoutCap(RuntimeModelProfile profile) {
        return Math.max(profile.requestTimeoutSeconds(), profile.executionTimeoutSeconds());
    }

    private static boolean isPositive(Integer value) {
        return value != null && value > 0;
    }

    private static int clampPositiveTimeout(Integer override, int fallback, int cap) {
        return isPositive(override) ? Math.max(1, Math.min(override, cap)) : Math.max(1, fallback);
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
