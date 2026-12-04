package com.athena.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.storage.ObjectStorageService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SandboxToolExecutorTest {

    private AthenaProperties properties;
    private SandboxExecutionClient executionClient;
    private SandboxWorkspaceService workspaceService;
    private ObjectStorageService objectStorageService;
    private SandboxToolExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new AthenaProperties();
        executionClient = mock(SandboxExecutionClient.class);
        when(executionClient.isIsolatedRuntimeAvailable()).thenReturn(true);
        workspaceService = mock(SandboxWorkspaceService.class);
        objectStorageService = mock(ObjectStorageService.class);
        executor =
                new SandboxToolExecutor(
                        properties, executionClient, workspaceService, objectStorageService);
    }

    @Test
    void mergesInputFilesExecutesSandboxAndPersistsArtifacts() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setInputFileIds(List.of("file_run_1"));

        List<SandboxInputFile> loadedInputs =
                List.of(
                        new SandboxInputFile("a.csv", "a".getBytes(StandardCharsets.UTF_8)),
                        new SandboxInputFile("b.csv", "b".getBytes(StandardCharsets.UTF_8)));
        when(workspaceService.loadInputFiles("sess_1", "usr_1", List.of("file_arg_1", "file_run_1")))
                .thenReturn(loadedInputs);

        List<SandboxArtifactFile> rawArtifacts =
                List.of(
                        new SandboxArtifactFile(
                                "summary.csv", "x,y\n1,2\n".getBytes(StandardCharsets.UTF_8), 8L));
        when(executionClient.execute(any()))
                .thenReturn(new SandboxExecutionResult(0, false, "rows=1\n", false, rawArtifacts));
        when(workspaceService.persistArtifacts("sess_1", "usr_1", "rtcall_1", rawArtifacts))
                .thenReturn(
                        List.of(
                                new SavedArtifactInfo(
                                        "file_art_1", "summary.csv", "text/csv", 8L, 0)));

        ToolExecutionResult res =
                executor.execute(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_1",
                                "sandbox_execute",
                                "{}",
                                "rtcall_1"),
                        Map.of(
                                "runtime",
                                "python",
                                "script",
                                "print('rows=1')",
                                "input_file_ids",
                                List.of("file_arg_1"),
                                "timeout_seconds",
                                45));

        assertTrue(res.success());
        assertTrue(res.outputText().contains("rows=1"));
        assertTrue(res.outputText().contains("summary.csv"));
        assertTrue(res.outputText().contains("file_art_1"));
        assertEquals("ok", res.outcome().get("status"));

        ArgumentCaptor<SandboxExecutionRequest> reqCaptor =
                ArgumentCaptor.forClass(SandboxExecutionRequest.class);
        verify(executionClient).execute(reqCaptor.capture());
        assertEquals("python", reqCaptor.getValue().runtime());
        assertEquals(45, reqCaptor.getValue().timeout().toSeconds());
        assertEquals(2, reqCaptor.getValue().inputFiles().size());
        verify(objectStorageService)
                .putBytes(any(), any(), eq("text/plain; charset=utf-8"));
    }

    @Test
    void mapsNonZeroExitAndTimeoutToErrors() {
        when(workspaceService.loadInputFiles("sess_1", "usr_1", List.of())).thenReturn(List.of());
        when(executionClient.execute(any()))
                .thenReturn(new SandboxExecutionResult(1, false, "Traceback...", false, List.of()));

        ToolExecutionResult failed =
                executor.execute(
                        null,
                        new ToolExecutionContext(
                                "run_1", "sess_1", "usr_1", "c1", "sandbox_execute", "{}"),
                        Map.of("runtime", "python", "script", "raise Exception('boom')"));
        assertFalse(failed.success());
        assertEquals("sandbox_execution_failed", failed.errorCode());
        assertTrue(failed.outputText().contains("Traceback..."));

        when(executionClient.execute(any()))
                .thenReturn(new SandboxExecutionResult(-1, true, "hung", false, List.of()));
        ToolExecutionResult timedOut =
                executor.execute(
                        null,
                        new ToolExecutionContext(
                                "run_1", "sess_1", "usr_1", "c2", "sandbox_execute", "{}"),
                        Map.of("runtime", "bash", "script", "sleep 200"));
        assertFalse(timedOut.success());
        assertEquals("sandbox_execution_timeout", timedOut.errorCode());
    }

    @Test
    void blocksExecutionWhenIsolatedRuntimeUnavailable() {
        when(executionClient.isIsolatedRuntimeAvailable()).thenReturn(false);
        assertFalse(executor.isAvailable());

        ToolExecutionResult res =
                executor.execute(
                        null,
                        new ToolExecutionContext(
                                "run_1", "sess_1", "usr_1", "c_local", "sandbox_execute", "{}"),
                        Map.of("runtime", "python", "script", "print('local host')"));
        assertFalse(res.success());
        assertEquals("sandbox_isolation_required", res.errorCode());
        org.mockito.Mockito.verify(executionClient, org.mockito.Mockito.never()).execute(any());
    }

    @Test
    void enforcesApprovedPayloadSha256BindingBeforeExecution() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setInputFileIds(List.of("file_1"));
        String script = "def run():\n    return 42\nprint(run())\n";
        String expectedSha =
                SandboxModels.computeSandboxApprovalHash("python", script, List.of("file_1"), 30);

        when(workspaceService.loadInputFiles("sess_1", "usr_1", List.of("file_1")))
                .thenReturn(List.of());
        when(executionClient.execute(any()))
                .thenReturn(new SandboxExecutionResult(0, false, "42\n", false, List.of()));

        ToolExecutionResult mismatch =
                executor.execute(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_tampered",
                                "sandbox_execute",
                                "{}",
                                "rtcall_1",
                                expectedSha),
                        Map.of(
                                "runtime",
                                "python",
                                "script",
                                script + "print('tampered')",
                                "timeout_seconds",
                                30));
        assertFalse(mismatch.success());
        assertEquals("sandbox_approval_hash_mismatch", mismatch.errorCode());
        org.mockito.Mockito.verify(executionClient, org.mockito.Mockito.never()).execute(any());

        ToolExecutionResult matched =
                executor.execute(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_ok",
                                "sandbox_execute",
                                "{}",
                                "rtcall_1",
                                expectedSha),
                        Map.of("runtime", "python", "script", script, "timeout_seconds", 30));
        assertTrue(matched.success());
        verify(executionClient).execute(any());
    }
}
