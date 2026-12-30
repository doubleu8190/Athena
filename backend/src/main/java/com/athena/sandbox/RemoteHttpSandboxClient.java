package com.athena.sandbox;

import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.SandboxProperties;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import okio.Buffer;
import okio.BufferedSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 远程 Docker 沙盒编排网关 HTTP 客户端（基于 OkHttp，禁用重定向并严格限制响应体大小）。 */
public class RemoteHttpSandboxClient implements SandboxExecutionClient {

    private static final Logger log = LoggerFactory.getLogger(RemoteHttpSandboxClient.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final long RESPONSE_ENVELOPE_OVERHEAD_BYTES = 8L * 1024 * 1024;
    private static final Duration GATEWAY_OVERHEAD_BUFFER = Duration.ofSeconds(15);
    private static final Duration CANCEL_REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final RequestBody EMPTY_JSON_BODY =
            RequestBody.create("{}", HttpClientConfig.JSON_MEDIA_TYPE);

    private final SandboxProperties sandboxProperties;
    private final OkHttpClient httpClient;
    private final int maxResponseBytes;
    private final ObjectMapper responseMapper;

    public RemoteHttpSandboxClient(SandboxProperties sandboxProperties, OkHttpClient okHttpClient) {
        this(sandboxProperties, okHttpClient, resolveDefaultMaxResponseBytes(sandboxProperties));
    }

    static int resolveDefaultMaxResponseBytes(SandboxProperties sandboxProperties) {
        long configuredBase = Math.max(0L, sandboxProperties.maxResponseBytes());
        long rawArtifactsQuota = Math.max(0L, sandboxProperties.maxArtifactsTotalBytes());
        long base64ArtifactsBytes = ((rawArtifactsQuota + 2L) / 3L) * 4L;
        long required = base64ArtifactsBytes + RESPONSE_ENVELOPE_OVERHEAD_BYTES;
        long effective = Math.max(configuredBase, required);
        return (int) Math.min(Integer.MAX_VALUE - 8L, effective);
    }

    RemoteHttpSandboxClient(
            SandboxProperties sandboxProperties, OkHttpClient okHttpClient, int maxResponseBytes) {
        this.sandboxProperties = sandboxProperties;
        this.httpClient =
                (okHttpClient != null ? okHttpClient : new OkHttpClient())
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build();
        this.maxResponseBytes = maxResponseBytes;
        int maxStringLen =
                Math.max(Math.max(1, sandboxProperties.maxResponseBytes()), maxResponseBytes);
        ObjectMapper copied = JSON_MAPPER.copy();
        copied.getFactory()
                .setStreamReadConstraints(
                        StreamReadConstraints.builder().maxStringLength(maxStringLen).build());
        this.responseMapper = copied;
    }

    @Override
    public boolean isRemote() {
        return true;
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request) {
        return execute(request, ExecutionControl.NONE);
    }

    @Override
    public SandboxExecutionResult execute(
            SandboxExecutionRequest request, ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        if (effectiveControl.isCancelled()) {
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
        }
        if (request == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        String endpoint = CommonUtils.trimToNull(sandboxProperties.endpoint());
        String authToken = CommonUtils.trimToNull(sandboxProperties.authToken());
        if (endpoint == null || authToken == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        }

        String url = endpoint.replaceAll("/+$", "") + "/v1/execute";
        int timeoutSec = SandboxModels.resolveTimeoutSeconds(request.timeout(), sandboxProperties);
        Duration callTimeout = Duration.ofSeconds(timeoutSec).plus(GATEWAY_OVERHEAD_BUFFER);

        try {
            byte[] payloadBytes = JSON_MAPPER.writeValueAsBytes(buildPayload(request, timeoutSec));
            Request.Builder reqBuilder =
                    new Request.Builder()
                            .url(url)
                            .header("Content-Type", "application/json")
                            .header("X-Sandbox-Token", authToken);
            if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()) {
                reqBuilder.header("X-Idempotency-Key", request.idempotencyKey().trim());
            }
            Request httpReq =
                    reqBuilder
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

            Call call = callClient.newCall(httpReq);
            try (AutoCloseable cancelGuard =
                            effectiveControl.bind(() -> {
                                call.cancel();
                                cancelRemoteExecutionAsync(
                                        endpoint, authToken, request.executionId());
                            });
                    Response response = call.execute()) {
                verifyHttpStatus(response.code(), request.executionId(), request.idempotencyKey());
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
            if (effectiveControl.isCancelled()) {
                throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
            }
            if (HttpClientConfig.isTimeoutException(e)) {
                throw new DomainException(HttpStatus.GATEWAY_TIMEOUT, "sandbox_timeout");
            }
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        } catch (Exception e) {
            if (effectiveControl.isCancelled()) {
                throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "sandbox_cancelled");
            }
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        }
    }

    private void cancelRemoteExecutionAsync(String endpoint, String authToken, String executionId) {
        String safeExecId = CommonUtils.trimToNull(executionId);
        if (safeExecId == null) {
            return;
        }
        String cancelUrl =
                endpoint.replaceAll("/+$", "") + "/v1/executions/" + safeExecId + "/cancel";
        Thread.ofVirtual()
                .name("athena-sandbox-cancel-", 0)
                .start(() -> {
                    OkHttpClient cancelClient =
                            httpClient
                                    .newBuilder()
                                    .callTimeout(CANCEL_REQUEST_TIMEOUT)
                                    .readTimeout(CANCEL_REQUEST_TIMEOUT)
                                    .build();
                    Request cancelReq =
                            new Request.Builder()
                                    .url(cancelUrl)
                                    .header("Content-Type", "application/json")
                                    .header("X-Sandbox-Token", authToken)
                                    .post(EMPTY_JSON_BODY)
                                    .build();
                    try (Response ignored = cancelClient.newCall(cancelReq).execute()) {
                        // 尽力通知远端网关终止容器
                    } catch (Exception e) {
                        log.debug(
                                "sandbox_remote_cancel_failed execution_id={} err={}",
                                safeExecId,
                                e.getMessage());
                    }
                });
    }

    private static void verifyHttpStatus(int status, String executionId, String idempotencyKey) {
        if (status == 401 || status == 403) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "sandbox_auth_failed");
        }
        if (status == 429) {
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "sandbox_busy");
        }
        if (status == 400 || status == 413 || status == 422) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        }
        if (status == 409) {
            String keyHash =
                    idempotencyKey == null || idempotencyKey.isBlank()
                            ? ""
                            : Hashes.sha256Hex(
                                    idempotencyKey.trim().getBytes(StandardCharsets.UTF_8));
            log.warn(
                    "sandbox_idempotency_conflict execution_id={} key_hash={}",
                    executionId,
                    keyHash);
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
        }
        if (status < 200 || status >= 300) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");
        }
    }

    private static Map<String, Object> buildPayload(
            SandboxExecutionRequest request, int timeoutSec) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (request.executionId() != null) {
            payload.put("execution_id", request.executionId());
        }
        if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()) {
            payload.put("idempotency_key", request.idempotencyKey().trim());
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
        if (request.memoryLimitMb() != null && request.memoryLimitMb() > 0) {
            payload.put("memory_limit_mb", request.memoryLimitMb());
        }
        payload.put("input_files", buildInputFilesPayload(request.inputFiles()));
        return payload;
    }

    private static List<Map<String, Object>> buildInputFilesPayload(
            List<SandboxInputFile> inputFiles) {
        List<Map<String, Object>> filesPayload = new ArrayList<>();
        if (inputFiles == null) {
            return filesPayload;
        }
        for (SandboxInputFile f : inputFiles) {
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
        return filesPayload;
    }

    private SandboxExecutionResult parseResponse(byte[] respBytes) throws IOException {
        JsonNode root = responseMapper.readTree(respBytes);
        return new SandboxExecutionResult(
                root.path("exit_code").asInt(-1),
                root.path("timed_out").asBoolean(false),
                root.path("output").asText(""),
                root.path("truncated").asBoolean(false),
                parseArtifacts(root.get("artifacts")),
                root.path("artifacts_truncated").asBoolean(false),
                parseWarnings(root.get("warnings")));
    }

    private static List<SandboxArtifactFile> parseArtifacts(JsonNode artifactsNode) {
        List<SandboxArtifactFile> artifacts = new ArrayList<>();
        if (artifactsNode == null || !artifactsNode.isArray()) {
            return List.of();
        }
        for (JsonNode item : artifactsNode) {
            String filename = item.path("filename").asText("");
            String contentB64 = item.path("content_base64").asText("");
            if (filename.isBlank()) {
                continue;
            }
            byte[] decoded = Base64.getDecoder().decode(contentB64);
            artifacts.add(new SandboxArtifactFile(filename, decoded, decoded.length));
        }
        return List.copyOf(artifacts);
    }

    private static List<String> parseWarnings(JsonNode warningsNode) {
        if (warningsNode == null || !warningsNode.isArray()) {
            return List.of();
        }
        List<String> warnings = new ArrayList<>();
        for (JsonNode w : warningsNode) {
            if (w.isTextual()) {
                warnings.add(w.asText());
            }
        }
        return List.copyOf(warnings);
    }

    private static byte[] readBoundedBytes(BufferedSource source, int maxBytes) throws IOException {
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
                throw new DomainException(HttpStatus.BAD_GATEWAY, "sandbox_response_too_large");
            }
        }
        return out.readByteArray();
    }
}
