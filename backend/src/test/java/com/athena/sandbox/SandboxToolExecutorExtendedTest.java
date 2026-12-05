package com.athena.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SandboxToolExecutorExtendedTest {

    private static ToolExecutionContext ctx(String hash) {
        return new ToolExecutionContext("run_1", "ses_1", "usr_1", "call_1", "sandbox_execute", "{}", "rtc_1", hash);
    }

    @Test
    void execute_coversValidationErrorsErrorMappingTimeoutFailureAndArtifacts() {
        AthenaProperties props = new AthenaProperties();
        SandboxExecutionClient client = mock(SandboxExecutionClient.class);
        SandboxWorkspaceService workspace = mock(SandboxWorkspaceService.class);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SandboxToolExecutor executor = new SandboxToolExecutor(props, client, workspace, storage);

        // Unavailable when isolated runtime false
        when(client.isIsolatedRuntimeAvailable()).thenReturn(false);
        assertThat(executor.execute(null, ctx(null), Map.of()).errorCode()).isEqualTo("sandbox_isolation_required");

        when(client.isIsolatedRuntimeAvailable()).thenReturn(true);
        assertThat(executor.execute(null, null, Map.of()).errorCode()).isEqualTo("tool_context_invalid");
        assertThat(executor.execute(null, ctx(null), Map.of("runtime", "ruby", "script", "1")).errorCode())
                .isEqualTo("sandbox_runtime_unsupported");
        assertThat(executor.execute(null, ctx(null), Map.of("script", "  ")).errorCode())
                .isEqualTo("sandbox_script_invalid");
        assertThat(executor.execute(null, ctx(null), Map.of("script", "a".repeat(65_000))).errorCode())
                .isEqualTo("sandbox_script_invalid");

        // Approval hash mismatch
        assertThat(executor.execute(null, ctx("badhash"), Map.of("runtime", "python", "script", "print(1)")).errorCode())
                .isEqualTo("sandbox_approval_hash_mismatch");

        // Input file load error
        RunEntity run = new RunEntity();
        run.setInputFileIds(List.of("f_1"));
        when(workspace.loadInputFiles("ses_1", "usr_1", List.of("f_1")))
                .thenThrow(new DomainException(HttpStatus.NOT_FOUND, "session_file_not_found"));
        assertThat(executor.execute(run, ctx(null), Map.of("script", "print(1)")).errorCode())
                .isEqualTo("session_file_not_found");

        // Error mappings from sandboxExecutionClient
        org.mockito.Mockito.doReturn(List.of()).when(workspace).loadInputFiles(any(), any(), any());
        for (String code : List.of("sandbox_busy", "sandbox_timeout", "sandbox_auth_failed", "sandbox_request_invalid", "other")) {
            doThrow(new DomainException(HttpStatus.SERVICE_UNAVAILABLE, code)).when(client).execute(any());
            ToolExecutionResult r = executor.execute(null, ctx(null), Map.of("script", "print(1)", "timeout_seconds", 10));
            assertThat(r.errorCode()).isEqualTo(code);
        }
        doThrow(new RuntimeException("boom")).when(client).execute(any());
        assertThat(executor.execute(null, ctx(null), Map.of("script", "print(1)")).errorCode())
                .isEqualTo("sandbox_execution_failed");

        // Timeout & non-zero exit
        org.mockito.Mockito.doReturn(new SandboxExecutionResult(-1, true, "", false, List.of()))
                .when(client).execute(any());
        assertThat(executor.execute(null, ctx(null), Map.of("script", "print(1)")).errorCode())
                .isEqualTo("sandbox_execution_timeout");

        org.mockito.Mockito.doReturn(new SandboxExecutionResult(2, false, "", false, List.of()))
                .when(client).execute(any());
        assertThat(executor.execute(null, ctx(null), Map.of("script", "print(1)")).errorCode())
                .isEqualTo("sandbox_execution_failed");

        // Success with artifacts + artifactsTruncated + log upload failure swallowed
        SandboxArtifactFile af = new SandboxArtifactFile("res.csv", "a,b".getBytes(StandardCharsets.UTF_8), 3L);
        org.mockito.Mockito.doReturn(new SandboxExecutionResult(0, false, "ok line", false, List.of(af), true, List.of()))
                .when(client).execute(any());
        when(workspace.persistArtifacts(eq("ses_1"), eq("usr_1"), eq("rtc_1"), any()))
                .thenReturn(List.of(new SavedArtifactInfo("f_out", "res.csv", "text/csv", 3L, 0)));
        doThrow(new RuntimeException("s3 err")).when(storage).putBytes(any(), any(), any());

        ToolExecutionResult ok = executor.execute(null, ctx(null), Map.of("script", "print(1)"));
        assertThat(ok.success()).isTrue();
        assertThat(ok.outputText()).contains("res.csv").contains("跳过");
    }
}
