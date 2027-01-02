package com.athena.tracing;

import com.athena.common.Exceptions;
import com.athena.config.properties.OtlpTracingProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import jakarta.annotation.PreDestroy;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于 OTLP/HTTP JSON 协议的轻量异步 Trace 导出器。
 */
@Component
public class OtlpTraceExporter implements AutoCloseable {

    public static final String SPAN_STATUS_OK = "OK";
    public static final String SPAN_STATUS_ERROR = "ERROR";

    private static final int MAX_STATUS_MESSAGE_LENGTH = 512;
    private static final Logger log = LoggerFactory.getLogger(OtlpTraceExporter.class);
    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^([0-9a-fA-F]{2})-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-([0-9a-fA-F]{2})$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final String METRIC_NAME = "athena.otlp.export.spans";
    private static final String EXPORT_DURATION_METRIC_NAME = "athena.otlp.export.duration";
    private static final String IN_FLIGHT_METRIC_NAME = "athena.otlp.export.in_flight";
    private static final String OUTCOME_TAG = "outcome";
    private static final String OUTCOME_SUCCESS = "success";
    private static final String OUTCOME_HTTP_ERROR = "http_error";
    private static final String OUTCOME_FAILURE = "failure";
    private static final String OUTCOME_DROPPED = "dropped";
    private static final String OTLP_STATUS_CODE_ERROR = "STATUS_CODE_ERROR";
    private static final String OTLP_STATUS_CODE_OK = "STATUS_CODE_OK";
    private static final String INVALID_VERSION_FF = "ff";
    private static final int HTTP_SUCCESS_MIN = 200;
    private static final int HTTP_SUCCESS_MAX_EXCLUSIVE = 300;
    private static final int TRACE_ID_BYTES = 16;
    private static final int SPAN_ID_BYTES = 8;
    private static final int SPAN_KIND_INTERNAL = 1;
    private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";
    private static final String ZERO_SPAN_ID = "0000000000000000";
    private static final String SCOPE_NAME = "athena.graph.runtime";
    private static final String SCOPE_VERSION = "1.0.0";
    private static final String HEADER_CONTENT_TYPE = "Content-Type";
    private static final String MEDIA_TYPE_JSON = "application/json";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get(MEDIA_TYPE_JSON);
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String FIELD_RESOURCE_SPANS = "resourceSpans";
    private static final String FIELD_RESOURCE = "resource";
    private static final String FIELD_ATTRIBUTES = "attributes";
    private static final String FIELD_SCOPE_SPANS = "scopeSpans";
    private static final String FIELD_SCOPE = "scope";
    private static final String FIELD_SPANS = "spans";
    private static final String FIELD_TRACE_ID = "traceId";
    private static final String FIELD_SPAN_ID = "spanId";
    private static final String FIELD_PARENT_SPAN_ID = "parentSpanId";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_VERSION = "version";
    private static final String FIELD_KIND = "kind";
    private static final String FIELD_START_TIME_UNIX_NANO = "startTimeUnixNano";
    private static final String FIELD_END_TIME_UNIX_NANO = "endTimeUnixNano";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_CODE = "code";
    private static final String FIELD_MESSAGE = "message";
    private static final String FIELD_KEY = "key";
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_STRING_VALUE = "stringValue";
    private static final String FIELD_INT_VALUE = "intValue";
    private static final String FIELD_DOUBLE_VALUE = "doubleValue";
    private static final String FIELD_BOOL_VALUE = "boolValue";
    private static final String ATTR_SERVICE_NAME = "service.name";
    private static final String EVENT_ENCODE_FAILED = "otlp_export_encode_failed";
    private static final String EVENT_REQUEST_BUILD_FAILED = "otlp_export_request_build_failed";

    private final OtlpTracingProperties properties;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;
    private final Semaphore inFlightLimiter;
    @Nullable private final MeterRegistry meterRegistry;
    @Nullable private final Counter exportedSuccessCounter;
    @Nullable private final Counter exportedHttpErrorCounter;
    @Nullable private final Counter exportedFailureCounter;
    @Nullable private final Counter exportedDroppedCounter;

    @Autowired
    public OtlpTraceExporter(
            OtlpTracingProperties properties,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.properties = properties;
        this.objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        this.inFlightLimiter = new Semaphore(this.properties.maxInFlightExports());
        Duration timeout = Duration.ofMillis(this.properties.timeoutMs());
        int maxConcurrent = Math.max(5, this.properties.maxInFlightExports());
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(maxConcurrent);
        dispatcher.setMaxRequestsPerHost(maxConcurrent);
        this.httpClient =
                new OkHttpClient.Builder()
                        .dispatcher(dispatcher)
                        .connectTimeout(timeout)
                        .callTimeout(timeout)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
        if (this.meterRegistry != null) {
            this.exportedSuccessCounter =
                    Counter.builder(METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_SUCCESS)
                            .register(this.meterRegistry);
            this.exportedHttpErrorCounter =
                    Counter.builder(METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_HTTP_ERROR)
                            .register(this.meterRegistry);
            this.exportedFailureCounter =
                    Counter.builder(METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_FAILURE)
                            .register(this.meterRegistry);
            this.exportedDroppedCounter =
                    Counter.builder(METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_DROPPED)
                            .register(this.meterRegistry);
            Gauge.builder(
                            IN_FLIGHT_METRIC_NAME,
                            inFlightLimiter,
                            limiter ->
                                    this.properties.maxInFlightExports()
                                            - limiter.availablePermits())
                    .register(this.meterRegistry);
        } else {
            this.exportedSuccessCounter = null;
            this.exportedHttpErrorCounter = null;
            this.exportedFailureCounter = null;
            this.exportedDroppedCounter = null;
        }
    }

    /**
     * 判断 OTLP 导出器是否处于启用状态。
     */
    public boolean isEnabled() {
        return properties.enabled();
    }

    /**
     * 返回当前生效的 OTLP 追踪配置。
     */
    public OtlpTracingProperties getConfig() {
        return properties;
    }

    /**
     * 返回当前在飞的异步导出请求数量。
     */
    public int inFlightExports() {
        return properties.maxInFlightExports() - inFlightLimiter.availablePermits();
    }

    /**
     * 返回当前剩余可用的导出并发许可数量。
     */
    public int availablePermits() {
        return inFlightLimiter.availablePermits();
    }

    /**
     * 关闭底层 HTTP 客户端资源。
     */
    @Override
    @PreDestroy
    public void close() {
        httpClient.dispatcher().executorService().shutdown();
        httpClient.connectionPool().evictAll();
    }

    /**
     * 解析 W3C {@code traceparent} 请求头。
     */
    public static Optional<TraceParent> parseTraceparent(@Nullable String header) {
        if (header == null || header.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = TRACEPARENT_PATTERN.matcher(header.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String version = matcher.group(1).toLowerCase();
        String traceId = matcher.group(2).toLowerCase();
        String spanId = matcher.group(3).toLowerCase();
        if (INVALID_VERSION_FF.equals(version)
                || traceId.equals(ZERO_TRACE_ID)
                || spanId.equals(ZERO_SPAN_ID)) {
            return Optional.empty();
        }
        return Optional.of(new TraceParent(traceId, spanId, matcher.group(4).toLowerCase()));
    }

    /**
     * 生成 16 字节随机十六进制 Trace ID。
     */
    public static String newTraceId() {
        byte[] bytes = new byte[TRACE_ID_BYTES];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /**
     * 生成 8 字节随机十六进制 Span ID。
     */
    public static String newSpanId() {
        byte[] bytes = new byte[SPAN_ID_BYTES];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /**
     * 异步批量导出 Span；在飞请求超出上限时直接丢弃并累加指标，不阻断业务链路。
     */
    public void exportAsync(@Nullable List<SpanRecord> spans) {
        if (!properties.enabled() || spans == null || spans.isEmpty()) {
            return;
        }
        int spanCount = spans.size();
        String firstTraceId = spans.getFirst().traceId();
        if (!inFlightLimiter.tryAcquire()) {
            increment(exportedDroppedCounter, spanCount);
            log.warn(
                    "otlp_export_dropped trace_id={} span_count={} max_in_flight={}",
                    firstTraceId,
                    spanCount,
                    properties.maxInFlightExports());
            return;
        }
        long startNanos = System.nanoTime();
        String failureEvent = EVENT_ENCODE_FAILED;
        try {
            String payload = buildOtlpJsonPayload(spans);
            failureEvent = EVENT_REQUEST_BUILD_FAILED;
            Request request = buildHttpRequest(payload);
            httpClient
                    .newCall(request)
                    .enqueue(
                            new Callback() {
                                @Override
                                public void onFailure(Call call, IOException e) {
                                    recordExportCompletion(
                                            firstTraceId, spanCount, startNanos, null, e);
                                }

                                @Override
                                public void onResponse(Call call, Response response) {
                                    try (response) {
                                        recordExportCompletion(
                                                firstTraceId,
                                                spanCount,
                                                startNanos,
                                                response.code(),
                                                null);
                                    }
                                }
                            });
        } catch (Exception e) {
            inFlightLimiter.release();
            increment(exportedFailureCounter, spanCount);
            recordDuration(OUTCOME_FAILURE, startNanos);
            Throwable root = Exceptions.unwrapCause(e);
            log.warn(
                    "{} trace_id={} span_count={} err_type={} root_err_type={}",
                    failureEvent,
                    firstTraceId,
                    spanCount,
                    e.getClass().getSimpleName(),
                    root.getClass().getSimpleName(),
                    root);
        }
    }

    private Request buildHttpRequest(String payload) {
        Request.Builder req =
                new Request.Builder()
                        .url(properties.endpoint())
                        .header(HEADER_CONTENT_TYPE, MEDIA_TYPE_JSON)
                        .post(RequestBody.create(payload, JSON_MEDIA_TYPE));
        if (properties.authorizationHeader() != null
                && !properties.authorizationHeader().isBlank()) {
            req.header(HEADER_AUTHORIZATION, properties.authorizationHeader().trim());
        }
        return req.build();
    }

    private void recordExportCompletion(
            String traceId,
            int spanCount,
            long startNanos,
            @Nullable Integer statusCode,
            @Nullable Throwable err) {
        String outcome;
        try {
            if (err != null) {
                outcome = OUTCOME_FAILURE;
                recordDuration(outcome, startNanos);
                increment(exportedFailureCounter, spanCount);
                Throwable root = Exceptions.unwrapCause(err);
                log.warn(
                        "otlp_export_failed trace_id={} span_count={} err_type={}"
                                + " root_err_type={}",
                        traceId,
                        spanCount,
                        err.getClass().getSimpleName(),
                        root.getClass().getSimpleName(),
                        root);
            } else if (statusCode != null
                    && (statusCode < HTTP_SUCCESS_MIN
                            || statusCode >= HTTP_SUCCESS_MAX_EXCLUSIVE)) {
                outcome = OUTCOME_HTTP_ERROR;
                recordDuration(outcome, startNanos);
                increment(exportedHttpErrorCounter, spanCount);
                log.warn(
                        "otlp_export_http_error trace_id={} span_count={} status={}",
                        traceId,
                        spanCount,
                        statusCode);
            } else {
                outcome = OUTCOME_SUCCESS;
                recordDuration(outcome, startNanos);
                increment(exportedSuccessCounter, spanCount);
            }
        } finally {
            inFlightLimiter.release();
        }
    }

    private void recordDuration(String outcome, long startNanos) {
        if (meterRegistry == null) {
            return;
        }
        long elapsedNanos = Math.max(0L, System.nanoTime() - startNanos);
        Timer.builder(EXPORT_DURATION_METRIC_NAME)
                .tag(OUTCOME_TAG, outcome)
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private String buildOtlpJsonPayload(List<SpanRecord> spans) throws JsonProcessingException {
        List<Map<String, Object>> otlpSpans = new ArrayList<>(spans.size());
        for (SpanRecord span : spans) {
            otlpSpans.add(toOtlpSpan(span));
        }
        Map<String, Object> resource =
                Map.of(
                        FIELD_ATTRIBUTES,
                        List.of(
                                Map.of(
                                        FIELD_KEY,
                                        ATTR_SERVICE_NAME,
                                        FIELD_VALUE,
                                        Map.of(FIELD_STRING_VALUE, properties.serviceName()))));
        Map<String, Object> scopeSpan =
                Map.of(
                        FIELD_SCOPE,
                        Map.of(FIELD_NAME, SCOPE_NAME, FIELD_VERSION, SCOPE_VERSION),
                        FIELD_SPANS,
                        otlpSpans);
        Map<String, Object> root =
                Map.of(
                        FIELD_RESOURCE_SPANS,
                        List.of(
                                Map.of(
                                        FIELD_RESOURCE,
                                        resource,
                                        FIELD_SCOPE_SPANS,
                                        List.of(scopeSpan))));
        return objectMapper.writeValueAsString(root);
    }

    private static void increment(@Nullable Counter counter, int amount) {
        if (counter != null && amount > 0) {
            counter.increment(amount);
        }
    }

    private static Map<String, Object> toOtlpSpan(SpanRecord span) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(FIELD_TRACE_ID, span.traceId());
        map.put(FIELD_SPAN_ID, span.spanId());
        if (span.parentSpanId() != null && !span.parentSpanId().isBlank()) {
            map.put(FIELD_PARENT_SPAN_ID, span.parentSpanId());
        }
        map.put(FIELD_NAME, span.name());
        map.put(FIELD_KIND, SPAN_KIND_INTERNAL);
        map.put(FIELD_START_TIME_UNIX_NANO, String.valueOf(span.startTimeUnixNano()));
        map.put(FIELD_END_TIME_UNIX_NANO, String.valueOf(span.endTimeUnixNano()));
        map.put(FIELD_ATTRIBUTES, toOtlpAttributes(span.attributes()));
        String statusCode =
                SPAN_STATUS_ERROR.equalsIgnoreCase(span.statusCode())
                        ? OTLP_STATUS_CODE_ERROR
                        : OTLP_STATUS_CODE_OK;
        Map<String, Object> status = new LinkedHashMap<>();
        status.put(FIELD_CODE, statusCode);
        if (span.statusMessage() != null && !span.statusMessage().isBlank()) {
            String message = span.statusMessage();
            if (message.length() > MAX_STATUS_MESSAGE_LENGTH) {
                message = message.substring(0, MAX_STATUS_MESSAGE_LENGTH);
            }
            status.put(FIELD_MESSAGE, message);
        }
        map.put(FIELD_STATUS, status);
        return map;
    }

    private static List<Map<String, Object>> toOtlpAttributes(
            @Nullable Map<String, Object> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(attrs.size());
        for (Map.Entry<String, Object> entry : attrs.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            out.add(Map.of(FIELD_KEY, entry.getKey(), FIELD_VALUE, toAnyValue(entry.getValue())));
        }
        return out;
    }

    private static Map<String, Object> toAnyValue(Object value) {
        if (value instanceof Boolean b) {
            return Map.of(FIELD_BOOL_VALUE, b);
        }
        if (value instanceof Integer || value instanceof Long) {
            return Map.of(FIELD_INT_VALUE, String.valueOf(((Number) value).longValue()));
        }
        if (value instanceof Number n) {
            return Map.of(FIELD_DOUBLE_VALUE, n.doubleValue());
        }
        return Map.of(FIELD_STRING_VALUE, String.valueOf(value));
    }

    /**
     * 解析后的 W3C {@code traceparent} 上下文。
     */
    public record TraceParent(String traceId, String spanId, String flags) {}

    /**
     * 待导出的单条 Span 数据。
     */
    public record SpanRecord(
            String traceId,
            String spanId,
            @Nullable String parentSpanId,
            String name,
            long startTimeUnixNano,
            long endTimeUnixNano,
            String statusCode,
            @Nullable String statusMessage,
            @Nullable Map<String, Object> attributes) {}
}
