package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.common.enums.SandboxMode;
import com.athena.config.TestProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.sandbox.RemoteHttpSandboxClient;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.sandbox.SandboxWorkspaceService;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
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
        SandboxProperties sandbox =
                TestProperties.sandbox()
                        .mode(SandboxMode.REMOTE)
                        .endpoint("http://sandbox-gateway.invalid")
                        .authToken("token")
                        .toolEnabled(true)
                        .build();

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
        ObjectStorageService storage = new ObjectStorageService(StorageProperties.defaults());
        SandboxWorkspaceService workspace =
                new SandboxWorkspaceService(null, storage, null, sandbox);
        SandboxToolExecutor executor =
                new SandboxToolExecutor(sandbox, client, workspace, storage);
        return new SandboxToolProvider(executor, sandbox, new ToolArgumentsValidator());
    }

    private static ToolRunView runView(String runId) {
        return new ToolRunView("usr_1", "sess_1", 0, null, null, null, null, null);
    }

    @Test
    void failureOutcomePreservesTruncatedFalseWithoutEmbeddedErrorCode() {
        SandboxToolProvider provider =
                createProvider("{\"exit_code\":1,\"timed_out\":false,\"output\":\"Traceback boom\"}");
        ToolRunView run = runView("run_1");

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
        ToolRunView run = runView("run_2");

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
        assertThat(result.outputText()).contains("hung");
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
        ToolRunView run = runView("run_3");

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
