package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.common.enums.SandboxMode;
import com.athena.config.AthenaProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.PreparedToolCall;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.sandbox.RemoteHttpSandboxClient;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.sandbox.SandboxWorkspaceService;
import com.athena.storage.ObjectStorageService;
import java.time.Duration;
import java.util.Set;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;

class SandboxToolProviderTest {

    private static SandboxToolProvider createProvider(String responseJson) {
        AthenaProperties props = new AthenaProperties();
        SandboxProperties sandbox = props.getSandbox();
        sandbox.setMode(SandboxMode.REMOTE);
        sandbox.setEndpoint("http://sandbox-gateway.invalid");
        sandbox.setAuthToken("token");
        sandbox.setToolEnabled(true);

        OkHttpClient http =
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
                                                                responseJson,
                                                                MediaType.get("application/json")))
                                                .build())
                        .build();
        RemoteHttpSandboxClient client = new RemoteHttpSandboxClient(sandbox, http);
        ObjectStorageService storage = new ObjectStorageService(new StorageProperties());
        SandboxWorkspaceService workspace =
                new SandboxWorkspaceService(null, storage, null, sandbox);
        SandboxToolExecutor executor =
                new SandboxToolExecutor(sandbox, client, workspace, storage);
        return new SandboxToolProvider(executor, props, new ToolArgumentsValidator());
    }

    @Test
    void failureOutcomePreservesTruncatedFalseWithoutEmbeddedErrorCode() {
        SandboxToolProvider provider =
                createProvider("{\"exit_code\":1,\"timed_out\":false,\"output\":\"Traceback boom\"}");
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setSessionId("sess_1");
        run.setOwnerId("usr_1");

        ToolExecutionContext ctx =
                new ToolExecutionContext(
                        "run_1",
                        "sess_1",
                        "usr_1",
                        "call_1",
                        "sandbox_execute",
                        "{\"runtime\":\"python\",\"script\":\"raise Exception('boom')\"}",
                        "rtcall_1",
                        ToolOptions.DEFAULT);

        PreparedToolCall prepared = provider.prepare(run, ctx, false, Set.of());
        assertThat(prepared.isValid()).isTrue();

        ToolExecutionResult result = prepared.action().invoke(ctx, Duration.ofSeconds(30));
        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("sandbox_execution_failed");
        assertThat(result.outputText()).contains("Traceback boom");
        assertThat(result.outcome())
                .containsEntry("status", "error")
                .containsEntry("summary", result.outputText())
                .containsEntry("truncated", false)
                .doesNotContainKey("error_code");
    }

    @Test
    void timeoutOutcomePreservesTruncatedFalseWithoutEmbeddedErrorCode() {
        SandboxToolProvider provider =
                createProvider("{\"exit_code\":-1,\"timed_out\":true,\"output\":\"hung\"}");
        RunEntity run = new RunEntity();
        run.setId("run_2");
        run.setSessionId("sess_1");
        run.setOwnerId("usr_1");

        ToolExecutionContext ctx =
                new ToolExecutionContext(
                        "run_2",
                        "sess_1",
                        "usr_1",
                        "call_2",
                        "sandbox_execute",
                        "{\"runtime\":\"bash\",\"script\":\"sleep 100\"}",
                        "rtcall_2",
                        ToolOptions.DEFAULT);

        PreparedToolCall prepared = provider.prepare(run, ctx, false, Set.of());
        assertThat(prepared.isValid()).isTrue();

        ToolExecutionResult result = prepared.action().invoke(ctx, Duration.ofSeconds(30));
        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("sandbox_execution_timeout");
        assertThat(result.outcome())
                .containsEntry("status", "error")
                .containsEntry("summary", result.outputText())
                .containsEntry("truncated", false)
                .doesNotContainKey("error_code");
    }

    @Test
    void successOutcomePreservesStructuredFields() {
        SandboxToolProvider provider =
                createProvider(
                        "{\"exit_code\":0,\"timed_out\":false,\"output\":\"hello\\n\",\"truncated\":false}");
        RunEntity run = new RunEntity();
        run.setId("run_3");
        run.setSessionId("sess_1");
        run.setOwnerId("usr_1");

        ToolExecutionContext ctx =
                new ToolExecutionContext(
                        "run_3",
                        "sess_1",
                        "usr_1",
                        "call_3",
                        "sandbox_execute",
                        "{\"runtime\":\"python\",\"script\":\"print('hello')\"}",
                        "rtcall_3",
                        ToolOptions.DEFAULT);

        PreparedToolCall prepared = provider.prepare(run, ctx, false, Set.of());
        assertThat(prepared.isValid()).isTrue();

        ToolExecutionResult result = prepared.action().invoke(ctx, Duration.ofSeconds(30));
        assertThat(result.success()).isTrue();
        assertThat(result.errorCode()).isNull();
        assertThat(result.outputText()).contains("hello");
        assertThat(result.outcome())
                .containsEntry("status", "ok")
                .containsEntry("runtime", "python")
                .containsEntry("truncated", false);
    }
}
