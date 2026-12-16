package com.athena.sandbox;


import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.ArchivePaths;
import com.athena.common.Hashes;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.sandbox.SandboxModels.SandboxToolInvocation;
import com.athena.sandbox.SandboxModels.SandboxToolOutcome;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SandboxToolExecutorTest {

    @Test
    void blocksExecutionWhenIsolatedRuntimeUnavailableOffline() {
        SandboxProperties sandboxProps =
                TestProperties.sandbox()
                        .toolEnabled(true)
                        .build();
        LocalProcessSandboxClient localClient =
                new LocalProcessSandboxClient(sandboxProps, SkillProperties.defaults());
        ObjectStorageService storage = new ObjectStorageService(StorageProperties.defaults());
        SandboxWorkspaceService workspace =
                new SandboxWorkspaceService(null, storage, null, sandboxProps);
        SandboxToolExecutor executor =
                new SandboxToolExecutor(sandboxProps, localClient, workspace, storage);

        assertFalse(executor.isAvailable());
        SandboxToolOutcome res =
                executor.execute(
                        new SandboxToolInvocation(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "rtcall_1",
                                List.of(),
                                Map.of("runtime", "python", "script", "print('local host')")));
        assertFalse(res.success());
        assertEquals("sandbox_isolation_required", res.errorCode());
    }

    @Test
    void archivePathsValidatesNormalAndRejectsTraversalOffline() {
        assertEquals("scripts/calc.py", ArchivePaths.validateMemberPath("scripts/calc.py", false));
        assertEquals("scripts", ArchivePaths.validateMemberPath("scripts/", true));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> ArchivePaths.validateMemberPath("/etc/passwd", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_invalid");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> ArchivePaths.validateMemberPath("../etc/passwd", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_invalid");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> ArchivePaths.validateMemberPath("scripts\\a.py", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_invalid");
    }

    @Test
    void mergesInputFilesExecutesSandboxPersistsArtifactsAndUploadsLog() throws Exception {
        SandboxIntegrationTestSupport.withIsolatedPgMinioAndGateway(
                "it_sbx_exec_ok",
                props -> props.toolEnabled(true),
                (ctx, gateway, executor) -> {
                    Instant now = ctx.clock().instant();
                    SandboxIntegrationTestSupport.seedUserAndSession(
                            ctx.jdbc(), "usr_1", "sess_1", now);
                    SandboxIntegrationTestSupport.seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_1", "rtcall_1", now);

                    String runPrefix = UUID.randomUUID().toString().replace("-", "");
                    String keyA = "session-files/01/it-" + runPrefix + "-a";
                    String keyB = "session-files/01/it-" + runPrefix + "-b";
                    byte[] bytesA = "a".getBytes(StandardCharsets.UTF_8);
                    byte[] bytesB = "b".getBytes(StandardCharsets.UTF_8);
                    ctx.objectStorageService().putBytes(keyA, bytesA, "text/csv");
                    ctx.objectStorageService().putBytes(keyB, bytesB, "text/csv");
                    SandboxIntegrationTestSupport.seedSessionFileRow(
                            ctx.jdbc(), "file_arg_1", "sess_1", "usr_1", "a.csv",
                            "text/csv", bytesA.length, Hashes.sha256Hex(bytesA), keyA, now);
                    SandboxIntegrationTestSupport.seedSessionFileRow(
                            ctx.jdbc(), "file_run_1", "sess_1", "usr_1", "b.csv",
                            "text/csv", bytesB.length, Hashes.sha256Hex(bytesB), keyB, now);

                    String artifactB64 =
                            Base64.getEncoder()
                                    .encodeToString("x,y\n1,2\n".getBytes(StandardCharsets.UTF_8));
                    gateway.respondJson(
                            200,
                            """
                            {
                              "exit_code": 0,
                              "timed_out": false,
                              "output": "rows=1\\n",
                              "truncated": false,
                              "artifacts_truncated": false,
                              "artifacts": [
                                {"filename": "summary.csv", "content_base64": "%s"}
                              ]
                            }
                            """
                                    .formatted(artifactB64));

                    String executionId = null;
                    String artifactObjectKey = null;
                    try {
                        SandboxToolOutcome res =
                                executor.execute(
                                        new SandboxToolInvocation(
                                                "run_1",
                                                "sess_1",
                                                "usr_1",
                                                "rtcall_1",
                                                List.of("file_run_1"),
                                                Map.of(
                                                        "runtime", "python",
                                                        "script", "print('rows=1')",
                                                        "input_file_ids", List.of("file_arg_1"),
                                                        "timeout_seconds", 45)));

                        assertTrue(res.success());
                        assertTrue(res.outputText().contains("rows=1"));
                        assertTrue(res.outputText().contains("summary.csv"));
                        assertEquals("ok", res.outcome().get("status"));
                        executionId = (String) res.outcome().get("execution_id");

                        String reqJson = gateway.lastRequestBody().get();
                        assertThat(reqJson)
                                .contains("\"runtime\":\"python\"")
                                .contains("\"timeout_seconds\":45")
                                .contains("\"filename\":\"a.csv\"")
                                .contains("\"filename\":\"b.csv\"");

                        artifactObjectKey =
                                ctx.jdbc()
                                        .queryForObject(
                                                "SELECT object_key FROM session_files"
                                                        + " WHERE source_tool_call_id = ?",
                                                String.class,
                                                "rtcall_1");
                        assertThat(artifactObjectKey).isNotBlank();
                        assertThat(
                                        ctx.objectStorageService()
                                                .stat("skill-logs/run_1/" + executionId + ".log"))
                                .isNotNull();
                    } finally {
                        SandboxIntegrationTestSupport.deleteQuietly(
                                ctx.objectStorageService(), keyA);
                        SandboxIntegrationTestSupport.deleteQuietly(
                                ctx.objectStorageService(), keyB);
                        if (artifactObjectKey != null) {
                            SandboxIntegrationTestSupport.deleteQuietly(
                                    ctx.objectStorageService(), artifactObjectKey);
                        }
                        if (executionId != null) {
                            SandboxIntegrationTestSupport.deleteQuietly(
                                    ctx.objectStorageService(),
                                    "skill-logs/run_1/" + executionId + ".log");
                        }
                    }
                });
    }

    @Test
    void mapsNonZeroExitAndTimeoutToErrors() throws Exception {
        SandboxIntegrationTestSupport.withIsolatedPgMinioAndGateway(
                "it_sbx_exec_err",
                props -> props.toolEnabled(true),
                (ctx, gateway, executor) -> {
                    gateway.respondJson(
                            200,
                            "{\"exit_code\":1,\"timed_out\":false,\"output\":\"Traceback...\"}");
                    SandboxToolOutcome failed =
                            executor.execute(
                                    new SandboxToolInvocation(
                                            null,
                                            "sess_1",
                                            "usr_1",
                                            null,
                                            List.of(),
                                            Map.of(
                                                    "runtime", "python",
                                                    "script", "raise Exception('boom')")));
                    assertFalse(failed.success());
                    assertEquals("sandbox_execution_failed", failed.errorCode());
                    assertTrue(failed.outputText().contains("Traceback..."));

                    gateway.respondJson(
                            200,
                            "{\"exit_code\":-1,\"timed_out\":true,\"output\":\"hung\"}");
                    SandboxToolOutcome timedOut =
                            executor.execute(
                                    new SandboxToolInvocation(
                                            null,
                                            "sess_1",
                                            "usr_1",
                                            null,
                                            List.of(),
                                            Map.of("runtime", "bash", "script", "sleep 200")));
                    assertFalse(timedOut.success());
                    assertEquals("sandbox_execution_timeout", timedOut.errorCode());
                });
    }
}
