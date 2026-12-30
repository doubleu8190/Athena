package com.athena.sandbox;


import com.athena.config.TestProperties;
import com.athena.common.enums.SandboxMode;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.SandboxProperties;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RemoteHttpSandboxClientTest {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static SandboxProperties remoteProps() {
        SandboxProperties props =
                TestProperties.sandbox()
                        .mode(SandboxMode.REMOTE)
                        .endpoint("http://sandbox-gateway:8090/")
                        .authToken("token-xyz")
                        .timeoutSeconds(30)
                        .maxTimeoutSeconds(120)
                        .build();
        return props;
    }

    @Test
    void sendsAuthHeaderPayloadAndDecodesArtifacts() throws Exception {
        AtomicReference<Request> capturedReq = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        String artifactB64 =
                Base64.getEncoder().encodeToString("col1\n1\n".getBytes(StandardCharsets.UTF_8));
        String jsonResp =
                """
                {
                  "execution_id": "sbx_1",
                  "exit_code": 0,
                  "timed_out": false,
                  "output": "done\\n",
                  "truncated": false,
                  "artifacts": [
                    {"filename": "out.csv", "content_base64": "%s", "size_bytes": 7}
                  ],
                  "artifacts_truncated": false
                }
                """
                        .formatted(artifactB64);

        OkHttpClient client =
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain -> {
                                    Request req = chain.request();
                                    capturedReq.set(req);
                                    Buffer buf = new Buffer();
                                    if (req.body() != null) {
                                        req.body().writeTo(buf);
                                    }
                                    capturedBody.set(buf.readUtf8());
                                    return new Response.Builder()
                                            .request(req)
                                            .protocol(Protocol.HTTP_1_1)
                                            .code(200)
                                            .message("OK")
                                            .body(
                                                    ResponseBody.create(
                                                            jsonResp,
                                                            MediaType.get("application/json")))
                                            .build();
                                })
                        .build();

        RemoteHttpSandboxClient sandboxClient = new RemoteHttpSandboxClient(remoteProps(), client);
        assertTrue(sandboxClient.isRemote());

        SandboxExecutionResult res =
                sandboxClient.execute(
                        new SandboxExecutionRequest(
                                "sbx_1",
                                "python",
                                null,
                                null,
                                "print('hi')",
                                "{\"k\":1}",
                                Duration.ofSeconds(45),
                                List.of(
                                        new SandboxInputFile(
                                                "in.txt",
                                                "hello".getBytes(StandardCharsets.UTF_8)))));

        assertEquals(0, res.exitCode());
        assertFalse(res.timedOut());
        assertEquals("done\n", res.output());
        assertEquals(1, res.artifacts().size());
        assertEquals("out.csv", res.artifacts().get(0).filename());
        assertArrayEquals(
                "col1\n1\n".getBytes(StandardCharsets.UTF_8), res.artifacts().get(0).content());

        assertEquals("http://sandbox-gateway:8090/v1/execute", capturedReq.get().url().toString());
        assertEquals("token-xyz", capturedReq.get().header("X-Sandbox-Token"));
        assertNull(capturedReq.get().header("X-Idempotency-Key"));

        JsonNode sentJson = JSON_MAPPER.readTree(capturedBody.get());
        assertEquals("sbx_1", sentJson.get("execution_id").asText());
        assertEquals("python", sentJson.get("runtime").asText());
        assertEquals("print('hi')", sentJson.get("inline_script").asText());
        assertEquals(45, sentJson.get("timeout_seconds").asInt());
        assertEquals(1, sentJson.get("input_files").size());
        assertEquals("in.txt", sentJson.get("input_files").get(0).get("filename").asText());

        SandboxExecutionResult resWithKey =
                sandboxClient.execute(
                        new SandboxExecutionRequest(
                                "sbx_2",
                                "python",
                                null,
                                null,
                                "print('hi')",
                                "{\"k\":1}",
                                Duration.ofSeconds(45),
                                List.of(),
                                "  IDEM-HEADER-001  "));
        assertEquals(0, resWithKey.exitCode());
        assertEquals("IDEM-HEADER-001", capturedReq.get().header("X-Idempotency-Key"));
    }

    @Test
    void mapsErrorStatusCodesAndTimeouts() {
        assertMappedStatus(401, HttpStatus.BAD_GATEWAY, "sandbox_auth_failed");
        assertMappedStatus(429, HttpStatus.TOO_MANY_REQUESTS, "sandbox_busy");
        assertMappedStatus(400, HttpStatus.UNPROCESSABLE_ENTITY, "sandbox_request_invalid");
        assertMappedStatus(409, HttpStatus.CONFLICT, "idempotency_conflict");
        assertMappedStatus(503, HttpStatus.SERVICE_UNAVAILABLE, "sandbox_unavailable");

        OkHttpClient timeoutClient =
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain -> {
                                    throw new SocketTimeoutException("read timed out");
                                })
                        .build();
        RemoteHttpSandboxClient sandboxClient =
                new RemoteHttpSandboxClient(remoteProps(), timeoutClient);
        DomainException timeoutEx =
                assertThrows(
                        DomainException.class,
                        () ->
                                sandboxClient.execute(
                                        new SandboxExecutionRequest(
                                                "sbx_t",
                                                "bash",
                                                null,
                                                null,
                                                "sleep 5",
                                                "{}",
                                                Duration.ofSeconds(10),
                                                List.of())));
        assertEquals("sandbox_timeout", timeoutEx.getCode());
    }

    private static void assertMappedStatus(
            int httpCode, HttpStatus expectedStatus, String expectedCode) {
        Interceptor responder =
                chain ->
                        new Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(httpCode)
                                .message("ERR")
                                .body(
                                        ResponseBody.create(
                                                "{\"error\":\"err\"}",
                                                MediaType.get("application/json")))
                                .build();
        RemoteHttpSandboxClient client =
                new RemoteHttpSandboxClient(
                        remoteProps(),
                        new OkHttpClient.Builder().addInterceptor(responder).build());

        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                client.execute(
                                        new SandboxExecutionRequest(
                                                "sbx_e",
                                                "python",
                                                null,
                                                null,
                                                "print(1)",
                                                "{}",
                                                Duration.ofSeconds(10),
                                                List.of())));
        assertEquals(expectedStatus, ex.getStatus());
        assertEquals(expectedCode, ex.getCode());
    }

    @Test
    void accepts48MiBArtifactWhoseBase64PayloadExceeds64MiB() {
        byte[] raw48MiB = new byte[48 * 1024 * 1024];
        raw48MiB[0] = 0x50;
        raw48MiB[raw48MiB.length - 1] = 0x7A;
        String b64 = Base64.getEncoder().encodeToString(raw48MiB);
        String jsonResp =
                "{\"execution_id\":\"sbx_big\",\"exit_code\":0,\"timed_out\":false,\"output\":\"done\\n\",\"truncated\":false,\"artifacts\":[{\"filename\":\"big.bin\",\"content_base64\":\""
                        + b64
                        + "\",\"size_bytes\":"
                        + raw48MiB.length
                        + "}],\"artifacts_truncated\":false}";
        assertTrue(jsonResp.length() > 64 * 1024 * 1024);

        OkHttpClient client =
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain ->
                                        new Response.Builder()
                                                .request(chain.request())
                                                .protocol(Protocol.HTTP_1_1)
                                                .code(200)
                                                .message("OK")
                                                .body(
                                                        ResponseBody.create(
                                                                jsonResp,
                                                                MediaType.get("application/json")))
                                                .build())
                        .build();

        RemoteHttpSandboxClient sandboxClient = new RemoteHttpSandboxClient(remoteProps(), client);
        SandboxExecutionResult res =
                sandboxClient.execute(
                        new SandboxExecutionRequest(
                                "sbx_big",
                                "python",
                                null,
                                null,
                                "print('ok')",
                                "{}",
                                Duration.ofSeconds(30),
                                List.of()));

        assertEquals(0, res.exitCode());
        assertEquals(1, res.artifacts().size());
        assertEquals("big.bin", res.artifacts().get(0).filename());
        assertEquals(raw48MiB.length, res.artifacts().get(0).content().length);
        assertEquals(0x50, res.artifacts().get(0).content()[0]);
        assertEquals(0x7A, res.artifacts().get(0).content()[raw48MiB.length - 1]);
    }
}
