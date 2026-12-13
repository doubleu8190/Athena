package com.athena.sandbox;

import com.athena.config.properties.SandboxProperties;
import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import org.springframework.http.HttpStatus;

/**
 * 远程 Docker 沙盒编排网关 HTTP 客户端（基于 OkHttp，禁用重定向并严格限制响应体大小）。
 */
public class RemoteHttpSandboxClient implements SandboxExecutionClient {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final int DEFAULT_MAX_RESPONSE_BYTES = 96 * 1024 * 1024;
    private static final long RESPONSE_ENVELOPE_OVERHEAD_BYTES = 8L * 1024 * 1024;
    private static final Duration GATEWAY_OVERHEAD_BUFFER = Duration.ofSeconds(15);

    private final SandboxProperties sandboxProperties;
    private final OkHttpClient httpClient;
    private final int maxResponseBytes;
    private final ObjectMapper responseMapper;

    public RemoteHttpSandboxClient(SandboxProperties sandboxProperties, OkHttpClient okHttpClient) {
        this(
                Objects.requireNonNull(sandboxProperties, "sandboxProperties must not be null"),
                okHttpClient,
                resolveDefaultMaxResponseBytes(sandboxProperties));
    }

    static int resolveDefaultMaxResponseBytes(SandboxProperties sandboxProperties) {
        SandboxProperties requiredProps =
                Objects.requireNonNull(sandboxProperties, "sandboxProperties must not be null");
        long rawArtifactsQuota = Math.max(0L, requiredProps.getMaxArtifactsTotalBytes());
        long base64ArtifactsBytes = ((rawArtifactsQuota + 2L) / 3L) * 4L;
        long required = base64ArtifactsBytes + RESPONSE_ENVELOPE_OVERHEAD_BYTES;
        long effective = Math.max(DEFAULT_MAX_RESPONSE_BYTES, required);
        return (int) Math.min(Integer.MAX_VALUE - 8L, effective);
    }

    RemoteHttpSandboxClient(
            SandboxProperties sandboxProperties, OkHttpClient okHttpClient, int maxResponseBytes) {
        this.sandboxProperties =
                Objects.requireNonNull(sandboxProperties, "sandboxProperties must not be null");
        this.httpClient =
                (okHttpClient != null ? okHttpClient : new OkHttpClient())
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
        this.maxResponseBytes = maxResponseBytes;
        ObjectMapper copied = JSON_MAPPER.copy();
        copied.getFactory()
                .setStreamReadConstraints(
                        StreamReadConstraints.builder()
                                .maxStringLength(
                                        Math.max(DEFAULT_MAX_RESPONSE_BYTES, maxResponseBytes))
                                .build());
        this.responseMapper = copied;
    }

    @Override
    public boolean isRemote() {
        return true;
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request) {
        if (request == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        SandboxProperties cfg = sandboxProperties;
        String endpoint = cfg != null && cfg.getEndpoint() != null ? cfg.getEndpoint().trim() : "";
        String authToken =
                cfg != null && cfg.getAuthToken() != null ? cfg.getAuthToken().trim() : "";
        if (endpoint.isEmpty() || authToken.isEmpty()) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        }

        String url = stripTrailingSlash(endpoint) + "/v1/execute";
        int timeoutSec = resolveTimeoutSeconds(request.timeout(), cfg);
        Duration callTimeout = Duration.ofSeconds(timeoutSec).plus(GATEWAY_OVERHEAD_BUFFER);

        try {
            byte[] payloadBytes = JSON_MAPPER.writeValueAsBytes(buildPayload(request, timeoutSec));
            Request httpReq =
                    new Request.Builder()
                            .url(url)
                            .header("Content-Type", "application/json")
                            .header("X-Sandbox-Token", authToken)
                            .post(
                                    RequestBody.create(
                                            payloadBytes, HttpClientConfig.JSON_MEDIA_TYPE))
                            .build();

            OkHttpClient callClient =
                    httpClient
                            .newBuilder()
                            .callTimeout(callTimeout)
                            .readTimeout(callTimeout)
                            .build();

            try (Response response = callClient.newCall(httpReq).execute()) {
                int status = response.code();
                if (status == 401 || status == 403) {
                    throw new DomainException(HttpStatus.BAD_GATEWAY, "sandbox_auth_failed");
                }
                if (status == 429) {
                    throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "sandbox_busy");
                }
                if (status == 400 || status == 413 || status == 422) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
                }
                if (status < 200 || status >= 300) {
                    throw new DomainException(
                            HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
                }

                ResponseBody body = response.body();
                if (body == null) {
                    throw new DomainException(
                            HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
                }
                byte[] respBytes = readBoundedBytes(body.source(), maxResponseBytes);
                return parseResponse(respBytes);
            }
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            if (HttpClientConfig.isTimeoutException(e)) {
                throw new DomainException(HttpStatus.GATEWAY_TIMEOUT, "sandbox_timeout");
            }
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        } catch (Exception e) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        }
    }

    private static Map<String, Object> buildPayload(
            SandboxExecutionRequest request, int timeoutSec) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (request.executionId() != null) {
            payload.put("execution_id", request.executionId());
        }
        payload.put("runtime", SandboxModels.normalizeRuntime(request.runtime()));
        if (request.entrypoint() != null && !request.entrypoint().isBlank()) {
            payload.put("entrypoint", request.entrypoint());
        }
        if (request.packageZipBytes() != null && request.packageZipBytes().length > 0) {
            payload.put(
                    "package_zip_base64",
                    Base64.getEncoder().encodeToString(request.packageZipBytes()));
        }
        if (request.inlineScript() != null && !request.inlineScript().isEmpty()) {
            payload.put("inline_script", request.inlineScript());
        }
        payload.put(
                "parameters_json",
                request.parametersJson() != null && !request.parametersJson().isBlank()
                        ? request.parametersJson()
                        : "{}");
        payload.put("timeout_seconds", timeoutSec);

        List<Map<String, Object>> filesPayload = new ArrayList<>();
        if (request.inputFiles() != null) {
            for (SandboxInputFile f : request.inputFiles()) {
                if (f == null || f.filename() == null || f.content() == null) {
                    continue;
                }
                filesPayload.add(
                        Map.of(
                                "filename",
                                f.filename(),
                                "content_base64",
                                Base64.getEncoder().encodeToString(f.content())));
            }
        }
        payload.put("input_files", filesPayload);
        return payload;
    }

    private SandboxExecutionResult parseResponse(byte[] respBytes) throws IOException {
        JsonNode root = responseMapper.readTree(respBytes);
        int exitCode = root.path("exit_code").asInt(-1);
        boolean timedOut = root.path("timed_out").asBoolean(false);
        String output = root.path("output").asText("");
        boolean truncated = root.path("truncated").asBoolean(false);
        boolean artifactsTruncated = root.path("artifacts_truncated").asBoolean(false);

        List<SandboxArtifactFile> artifacts = new ArrayList<>();
        JsonNode artifactsNode = root.get("artifacts");
        if (artifactsNode != null && artifactsNode.isArray()) {
            for (JsonNode item : artifactsNode) {
                String filename = item.path("filename").asText("");
                String contentB64 = item.path("content_base64").asText("");
                if (filename.isBlank()) {
                    continue;
                }
                byte[] decoded = Base64.getDecoder().decode(contentB64);
                artifacts.add(new SandboxArtifactFile(filename, decoded, decoded.length));
            }
        }

        List<String> warnings = new ArrayList<>();
        JsonNode warningsNode = root.get("warnings");
        if (warningsNode != null && warningsNode.isArray()) {
            for (JsonNode w : warningsNode) {
                if (w.isTextual()) {
                    warnings.add(w.asText());
                }
            }
        }

        return new SandboxExecutionResult(
                exitCode,
                timedOut,
                output,
                truncated,
                List.copyOf(artifacts),
                artifactsTruncated,
                List.copyOf(warnings));
    }

    private static byte[] readBoundedBytes(BufferedSource source, int maxBytes)
            throws IOException {
        Buffer out = new Buffer();
        long total = 0L;
        while (!source.exhausted()) {
            long toRead = Math.min(8192L, (long) maxBytes + 1L - total);
            long read = source.read(out, toRead);
            if (read == -1L) {
                break;
            }
            total += read;
            if (total > maxBytes) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "sandbox_response_too_large");
            }
        }
        return out.readByteArray();
    }

    private static int resolveTimeoutSeconds(
            Duration requested, SandboxProperties cfg) {
        int defaultSec = cfg != null && cfg.getTimeoutSeconds() > 0 ? cfg.getTimeoutSeconds() : 60;
        int maxSec =
                cfg != null && cfg.getMaxTimeoutSeconds() > 0 ? cfg.getMaxTimeoutSeconds() : 180;
        int target =
                requested != null && !requested.isZero() && !requested.isNegative()
                        ? (int) Math.max(1L, requested.toSeconds())
                        : defaultSec;
        return Math.min(Math.max(1, target), Math.max(defaultSec, maxSec));
    }

    private static String stripTrailingSlash(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }
}
