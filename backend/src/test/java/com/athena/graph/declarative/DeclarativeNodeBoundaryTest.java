package com.athena.graph.declarative;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.conversation.nodes.LlmNodeExecutor;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.DiagnosticSeverity;
import com.athena.graph.declarative.GraphSpecModels.EdgeSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.nodes.BranchRouterNodeExecutor;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

class DeclarativeNodeBoundaryTest {

    @Test
    void llmNodeTruncatesInputWhenMaxInputCharsConfiguredAndIgnoresOverflow() {
        AtomicReference<String> capturedUserPrompt = new AtomicReference<>();
        LlmClient llmClient =
                new LlmClient() {
                    @Override
                    public Duration getCancelPollInterval() {
                        return Duration.ofMillis(50);
                    }

                    @Override
                    public LlmCompleteResult complete(
                            RuntimeModelProfile runtime, LlmRequest request) {
                        throw new UnsupportedOperationException("unused");
                    }

                    @Override
                    public LlmStreamResult stream(
                            RuntimeModelProfile runtime,
                            LlmRequest request,
                            LlmStreamListener listener,
                            ExecutionControl control) {
                        capturedUserPrompt.set(request.messages().getLast().plainText());
                        return new LlmStreamResult(
                                "ok", "", List.of(), LlmFinishReason.STOP, new LlmUsage(1, 1, 0));
                    }
                };
        ModelProfileService profileService =
                new ModelProfileService(
                        null, null, null, null, null, null, null, (com.athena.config.properties.McpProperties) null, null, null) {
                    @Override
                    public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
                        return new RuntimeModelProfile(
                                profileId,
                                "default",
                                "prov_1",
                                LlmProtocol.CHAT_COMPLETIONS,
                                "http://localhost",
                                "key",
                                "gpt",
                                "gpt",
                                128000,
                                TokenizerEncoding.CL100K_BASE,
                                false,
                                true,
                                false,
                                4096,
                                30,
                                1,
                                60,
                                null,
                                null,
                                false,
                                1);
                    }
                };
        LlmNodeRuntime runtime =
                new LlmNodeRuntime(null, "prof_1", llmClient, profileService, null);

        NodeSpec truncatedSpec =
                new NodeSpec(
                        "llm_trunc",
                        "llm_node",
                        "llm",
                        Map.of(
                                LlmNodeContract.CFG_INPUT_CHANNEL,
                                "user_text",
                                LlmNodeContract.CFG_OUTPUT_CHANNEL,
                                "answer",
                                LlmNodeContract.CFG_MAX_INPUT_CHARS,
                                5),
                        null,
                        null);
        StateUpdate truncated =
                (StateUpdate)
                        LlmNodeExecutor.create(truncatedSpec)
                                .execute(
                                        stateWith(Map.of("user_text", "0123456789")),
                                        nodeContextWith(runtime));
        assertThat(capturedUserPrompt.get()).isEqualTo("01234");
        assertThat(truncated.writes().get("answer")).isEqualTo("ok");

        NodeSpec overflowSpec =
                new NodeSpec(
                        "llm_overflow",
                        "llm_node",
                        "llm",
                        Map.of(
                                LlmNodeContract.CFG_INPUT_CHANNEL,
                                "user_text",
                                LlmNodeContract.CFG_OUTPUT_CHANNEL,
                                "answer",
                                LlmNodeContract.CFG_MAX_INPUT_CHARS,
                                3_000_000_000L),
                        null,
                        null);
        LlmNodeExecutor.create(overflowSpec)
                .execute(stateWith(Map.of("user_text", "0123456789")), nodeContextWith(runtime));
        assertThat(capturedUserPrompt.get()).isEqualTo("0123456789");
    }

    @Test
    void configValidatorRejectsOutOfRangeLongIntValuesAndMaxInputCharsOverflow() {
        NodeSpec llmNode =
                new NodeSpec(
                        "n_llm",
                        "llm_node",
                        "llm",
                        Map.of(LlmNodeContract.CFG_MAX_INPUT_CHARS, 4_294_967_297L),
                        null,
                        null);
        NodeSpec retrieveNode =
                new NodeSpec(
                        "n_ret",
                        RagNodeContract.NODE_TYPE_KNOWLEDGE_RETRIEVE,
                        "retrieve",
                        Map.of(RagNodeContract.CFG_CANDIDATE_LIMIT_PER_QUERY, 4_294_967_297L),
                        null,
                        null);
        GraphSpec spec =
                new GraphSpec(
                        1,
                        "boundary_test",
                        "Boundary Test",
                        "n_llm",
                        10,
                        Map.of(
                                "user_text",
                                new ChannelSpec("last_value", null, null, List.of(), 1)),
                        List.of(llmNode, retrieveNode),
                        List.of(
                                new EdgeSpec("e1", "n_llm", "n_ret", "always", null, null),
                                new EdgeSpec("e2", "n_ret", "__END__", "always", null, null)),
                        null,
                        null);
        DeclarativeNodeConfigValidator validator =
                new DeclarativeNodeConfigValidator(new CelExpressionEngine());
        List<GraphDiagnostic> diagnostics = new java.util.ArrayList<>();
        validator.validateNodeConfigsAndExpressions(
                spec,
                Map.of("n_llm", llmNode, "n_ret", retrieveNode),
                GraphReferenceLookup.permissive(),
                true,
                diagnostics);

        assertThat(
                        diagnostics.stream()
                                .filter(
                                        d ->
                                                d.severity() == DiagnosticSeverity.ERROR
                                                        && "NODE_CONFIG_OUT_OF_RANGE"
                                                                .equals(d.code()))
                                .map(GraphDiagnostic::field))
                .contains(
                        LlmNodeContract.CFG_MAX_INPUT_CHARS,
                        RagNodeContract.CFG_CANDIDATE_LIMIT_PER_QUERY);
    }

    @Test
    void branchRouterRethrowsGraphCancelledAndGraphShutdownExceptions() {
        NodeSpec routerSpec =
                new NodeSpec(
                        "router",
                        "branch_router",
                        "router",
                        Map.of(
                                "cases",
                                List.of(
                                        Map.of(
                                                "id",
                                                "c1",
                                                "expr",
                                                "true",
                                                "target",
                                                "next_node")),
                                "default_target",
                                "__END__"),
                        null,
                        null);
        CelExpressionEngine cancelEngine =
                new CelExpressionEngine() {
                    @Override
                    public boolean evalBoolean(
                            String expr,
                            Map<String, Object> state,
                            Map<String, Object> input,
                            Map<String, Object> meta) {
                        throw new GraphCancelledException("run cancelled");
                    }
                };
        NodeAction cancelAction = BranchRouterNodeExecutor.create(routerSpec, cancelEngine);
        assertThatThrownBy(() -> cancelAction.execute(stateWith(Map.of()), nodeContextWith(null)))
                .isInstanceOf(GraphCancelledException.class);

        CelExpressionEngine shutdownEngine =
                new CelExpressionEngine() {
                    @Override
                    public boolean evalBoolean(
                            String expr,
                            Map<String, Object> state,
                            Map<String, Object> input,
                            Map<String, Object> meta) {
                        throw new GraphShutdownException("run_1", "w1", 0L);
                    }
                };
        NodeAction shutdownAction = BranchRouterNodeExecutor.create(routerSpec, shutdownEngine);
        assertThatThrownBy(() -> shutdownAction.execute(stateWith(Map.of()), nodeContextWith(null)))
                .isInstanceOf(GraphShutdownException.class);
    }

    private static NodeStateView stateWith(Map<String, Object> values) {
        return new NodeStateView() {
            @Override
            public Object get(String channelName) {
                return values.get(channelName);
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> T get(String channelName, Class<T> type) {
                return (T) values.get(channelName);
            }

            @Override
            public long versionOf(String channelName) {
                return 0;
            }

            @Override
            public Map<String, Object> inputPayload() {
                return values;
            }

            @Override
            public Map<String, Object> snapshot() {
                return values;
            }
        };
    }

    private static NodeContext nodeContextWith(LlmNodeRuntime runtime) {
        ExecutionIdentity identity =
                new ExecutionIdentity("run_1", "thread_1", "branch_main", "w1", 0L, null, null);
        Map<Class<?>, Object> extensions =
                runtime == null ? Map.of() : Map.of(LlmNodeRuntime.class, runtime);
        return new NodeContext(
                new NodeTaskAddress("thread_1", "run_1", "", "ckpt_1", "task_1", 0),
                Map.of(),
                () -> false,
                new ExecutionSecurity(CapabilityPolicy.defaults(), null),
                ExecutionResources.empty(identity),
                ExecutionObservability.noop(),
                extensions);
    }
}
