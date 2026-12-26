package com.athena.sandbox;


import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.TestProperties;

import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.sandbox.SandboxModels.SandboxToolInvocation;
import com.athena.sandbox.SandboxModels.SandboxToolOutcome;
import com.athena.storage.ObjectStorageService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class SandboxToolExecutorExtendedTest {

    @Test
    void executeValidatesContextRuntimeAndScriptOffline() {
        SandboxProperties props =
                TestProperties.sandbox()
                        .toolEnabled(true)
                        .endpoint("https://sandbox.example.invalid")
                        .authToken("tok")
                        .build();
        RemoteHttpSandboxClient remoteClient =
                new RemoteHttpSandboxClient(props, new OkHttpClient());
        ObjectStorageService storage = new ObjectStorageService(StorageProperties.defaults());
        SandboxToolExecutor executor =
                new SandboxToolExecutor(props, remoteClient, null, storage);

        assertThat(executor.execute(null).errorCode()).isEqualTo("tool_context_invalid");
        assertThat(
                        executor.execute(
                                        new SandboxToolInvocation(
                                                "r1", "s1", "  ", "tc1", List.of(), Map.of()))
                                .errorCode())
                .isEqualTo("tool_context_invalid");
        assertThat(
                        executor.execute(
                                        new SandboxToolInvocation(
                                                "r1",
                                                "s1",
                                                "u1",
                                                "tc1",
                                                List.of(),
                                                Map.of("runtime", "ruby", "script", "1")))
                                .errorCode())
                .isEqualTo("sandbox_runtime_unsupported");
        assertThat(
                        executor.execute(
                                        new SandboxToolInvocation(
                                                "r1",
                                                "s1",
                                                "u1",
                                                "tc1",
                                                List.of(),
                                                Map.of("script", "  ")))
                                .errorCode())
                .isEqualTo("sandbox_script_invalid");
        assertThat(
                        executor.execute(
                                        new SandboxToolInvocation(
                                                "r1",
                                                "s1",
                                                "u1",
                                                "tc1",
                                                List.of(),
                                                Map.of("script", "a".repeat(65_000))))
                                .errorCode())
                .isEqualTo("sandbox_script_invalid");
    }

    @Test
    void executeCoversInputErrorGatewayMappingsTimeoutAndArtifactsTruncated() throws Exception {
        SandboxIntegrationTestSupport.withIsolatedPgMinioAndGateway(
                "it_sbx_ext",
                props -> props.toolEnabled(true),
                (ctx, gateway, executor) -> {
                    Instant now = ctx.clock().instant();
                    SandboxIntegrationTestSupport.seedUserAndSession(
                            ctx.jdbc(), "usr_1", "ses_1", now);
                    SandboxIntegrationTestSupport.seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "ses_1", "run_log_fail", "rtc_1", now);

                    SandboxToolOutcome missingInput =
                            executor.execute(
                                    new SandboxToolInvocation(
                                            "run_1",
                                            "ses_1",
                                            "usr_1",
                                            "rtc_1",
                                            List.of("f_missing"),
                                            Map.of("script", "print(1)")));
                    assertThat(missingInput.errorCode()).isEqualTo("session_file_not_found");

                    Map<Integer, String> statusToCode =
                            Map.of(
                                    429, "sandbox_busy",
                                    401, "sandbox_auth_failed",
                                    422, "sandbox_request_invalid",
                                    503, "sandbox_unavailable");
                    for (Map.Entry<Integer, String> entry : statusToCode.entrySet()) {
                        gateway.respondJson(entry.getKey(), "{\"error\":\"fail\"}");
                        SandboxToolOutcome err =
                                executor.execute(
                                        new SandboxToolInvocation(
                                                null,
                                                "ses_1",
                                                "usr_1",
                                                "rtc_1",
                                                List.of(),
                                                Map.of("script", "print(1)", "timeout_seconds", 10)));
                        assertThat(err.success()).isFalse();
                        assertThat(err.errorCode()).isEqualTo(entry.getValue());
                    }

                    gateway.respondJson(
                            200, "{\"exit_code\":-1,\"timed_out\":true,\"output\":\"\"}");
                    assertThat(
                                    executor.execute(
                                                    new SandboxToolInvocation(
                                                            null,
                                                            "ses_1",
                                                            "usr_1",
                                                            "rtc_1",
                                                            List.of(),
                                                            Map.of("script", "print(1)")))
                                            .errorCode())
                            .isEqualTo("sandbox_execution_timeout");

                    gateway.respondJson(
                            200, "{\"exit_code\":2,\"timed_out\":false,\"output\":\"\"}");
                    assertThat(
                                    executor.execute(
                                                    new SandboxToolInvocation(
                                                            null,
                                                            "ses_1",
                                                            "usr_1",
                                                            "rtc_1",
                                                            List.of(),
                                                            Map.of("script", "print(1)")))
                                            .errorCode())
                            .isEqualTo("sandbox_execution_failed");

                    String artB64 =
                            Base64.getEncoder()
                                    .encodeToString("a,b".getBytes(StandardCharsets.UTF_8));
                    gateway.respondJson(
                            200,
                            """
                            {
                              "exit_code": 0,
                              "timed_out": false,
                              "output": "ok line",
                              "truncated": false,
                              "artifacts_truncated": true,
                              "artifacts": [
                                {"filename": "res.csv", "content_base64": "%s"}
                              ]
                            }
                            """
                                    .formatted(artB64));

                    RemoteHttpSandboxClient client =
                            new RemoteHttpSandboxClient(
                                    ctx.sandboxProperties(), new OkHttpClient());
                    ObjectStorageService brokenLogStorage =
                            new ObjectStorageService(StorageProperties.defaults());
                    SandboxToolExecutor executorWithBrokenLogStorage =
                            new SandboxToolExecutor(
                                    ctx.sandboxProperties(),
                                    client,
                                    new com.athena.file.service.DefaultSandboxFilePort(
                                            ctx.sessionFileMapper(), ctx.sessionFileService()),
                                    brokenLogStorage);

                    SandboxToolOutcome ok =
                            executorWithBrokenLogStorage.execute(
                                    new SandboxToolInvocation(
                                            "run_log_fail",
                                            "ses_1",
                                            "usr_1",
                                            "rtc_1",
                                            List.of(),
                                            Map.of("script", "print(1)")));
                    assertThat(ok.success()).isTrue();
                    assertThat(ok.outputText()).contains("res.csv").contains("跳过");

                    String objectKey =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT object_key FROM session_files"
                                                    + " WHERE source_tool_call_id = ?",
                                            String.class,
                                            "rtc_1");
                    assertThat(objectKey).isNotBlank();
                    SandboxIntegrationTestSupport.deleteQuietly(
                            ctx.objectStorageService(), objectKey);
                });
    }
}
