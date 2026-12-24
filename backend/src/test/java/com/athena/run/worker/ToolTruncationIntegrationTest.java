package com.athena.run.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.SandboxMode;
import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.model.MessageModels;
import com.athena.org.service.OrgService;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer.ResponseSpec;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer.ToolCallSpec;
import com.athena.run.RunIntegrationTestSupport.RunContext;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.SessionContextEpisodeMapper;
import com.athena.run.mapper.SessionContextLedgerMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.worker.RunContextAssembler.AssembledContext;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class ToolTruncationIntegrationTest {

    private static final Instant NOW = RunIntegrationTestSupport.DEFAULT_NOW;
    private static final Pattern FILE_ID_PATTERN = Pattern.compile("file_id=([A-Za-z0-9_-]+)");

    private static final class InMemorySnapshotStore extends RunContextSnapshotStore {
        private final Map<String, RunContextSnapshot> snapshots = new ConcurrentHashMap<>();

        InMemorySnapshotStore(RunContext ctx) {
            super(null, ctx.clock(), true, java.time.Duration.ofMinutes(10), 1024 * 1024);
        }

        @Override
        public void save(RunContextSnapshot snapshot) {
            if (snapshot != null && snapshot.runId() != null) {
                snapshots.put(snapshot.runId(), snapshot);
            }
        }

        @Override
        public Optional<RunContextSnapshot> load(String runId) {
            return Optional.ofNullable(snapshots.get(runId));
        }

        @Override
        public void delete(String runId) {
            snapshots.remove(runId);
        }
    }

    private static final class StubToolBridge implements ToolExecutionBridge {
        private final List<Map<String, Object>> tools;
        private final BiFunction<ToolRunView, ToolExecutionContext, ToolExecutionResult> handler;

        StubToolBridge(
                List<Map<String, Object>> tools,
                BiFunction<ToolRunView, ToolExecutionContext, ToolExecutionResult> handler) {
            this.tools = tools;
            this.handler = handler;
        }

        @Override
        public List<Map<String, Object>> listToolsForRun(ToolRunView run, ToolOptions options) {
            return tools;
        }

        @Override
        public PreparedToolCall prepareToolCall(ToolRunView run, ToolExecutionContext context) {
            return PreparedToolCall.ready(
                    context.toolName(),
                    "builtin_" + context.toolName(),
                    "builtin",
                    false,
                    false,
                    ToolInterceptTarget.BUILTIN,
                    Map.of(),
                    null,
                    (execCtx, timeout) -> handler.apply(run, execCtx));
        }

        @Override
        public ToolExecutionResult executePreparedToolCall(
                PreparedToolCall prepared, ToolExecutionContext executionContext) {
            return prepared.action().invoke(executionContext, null);
        }

        @Override
        public ToolExecutionResult executeToolCall(ToolRunView run, ToolExecutionContext context) {
            return handler.apply(run, context);
        }
    }

    private static RunContextAssembler buildAssembler(
            RunContext ctx, LlmProperties llmProps, RunContextSnapshotStore snapshotStore) {
        return new RunContextAssembler(
                ctx.projectMapper(),
                ctx.conversationMessageMapper(),
                ctx.executionMessageMapper(),
                ctx.runToolCallMapper(),
                ctx.appCtx().getBean(SessionContextLedgerMapper.class),
                ctx.appCtx().getBean(SessionContextEpisodeMapper.class),
                ctx.systemPromptVersionMapper(),
                ctx.preferenceService(),
                ctx.modelProfileService(),
                ctx.tokenCounter(),
                ctx.openAiClient(),
                ctx.clock(),
                ctx.userMapper(),
                ctx.appCtx().getBean(OrgService.class),
                ctx.memoryService(),
                snapshotStore,
                llmProps,
                ctx.transactionTemplate());
    }

    private static ToolRoundCoordinator buildCoordinator(
            RunContext ctx,
            ToolExecutionBridge bridge,
            RunContextAssembler assembler,
            RunContextSnapshotStore snapshotStore,
            LlmProperties llmProps,
            SessionFileService fileService,
            SandboxToolExecutor sandboxExecutor) {
        RunWorkerProperties workerProps = TestProperties.runWorker()
                .cancelPollSeconds(0.1)
                .toolConcurrency(1)
                .build();
        return new ToolRoundCoordinator(
                ctx.runMapper(),
                ctx.runToolCallMapper(),
                ctx.runInputRequestMapper(),
                ctx.conversationMessageMapper(),
                ctx.sessionMapper(),
                ctx.executionMessageWriter(),
                bridge,
                ctx.eventPublisher(),
                ctx.subagentRunCoordinator(),
                assembler,
                snapshotStore,
                ctx.clock(),
                workerProps,
                llmProps,
                ctx.transactionTemplate(),
                fileService,
                sandboxExecutor,
                new RunExecutionControlRegistry());
    }

    private static RunEntity seedRunningRun(
            RunContext ctx, String runId, String sessionId, String ownerId, String profileId) {
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(),
                ctx.jdbc(),
                runId,
                sessionId,
                ownerId,
                RunStatus.RUNNING,
                NOW);
        ctx.jdbc().update(
                "UPDATE runs SET model_profile_id = ?, main_prompt_version_id = ?, "
                        + "worker_id = ?, execution_epoch = ?, context_cutoff_sequence = 1, "
                        + "lease_expires_at = ? WHERE id = ?",
                profileId,
                "sysprompt_main_initial",
                "worker-it",
                1L,
                java.sql.Timestamp.from(NOW.plusSeconds(300)),
                runId);
        ctx.jdbc().update("UPDATE sessions SET last_message_sequence = 1 WHERE id = ?", sessionId);
        RunEntity run = ctx.runMapper().selectById(runId);
        ctx.snapshotService().hydrate(run);
        return run;
    }

    private static String buildCandidatesJson(int count, int targetIdx, String marker) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i <= count; i++) {
            if (i > 1) {
                sb.append(",");
            }
            sb.append("{\"candidate_id\":\"CAND-").append(String.format("%03d", i))
                    .append("\",\"notes\":\"");
            if (i == targetIdx) {
                sb.append(marker).append(" ");
            }
            sb.append("面试记录与项目背景详情".repeat(8)).append("\"}");
        }
        sb.append("]");
        return sb.toString();
    }

    private static ObjectStorageService inMemoryStorage(Map<String, byte[]> store) {
        return new ObjectStorageService(StorageProperties.defaults()) {
            @Override
            public void putBytes(String key, byte[] content, String contentType) {
                validateKey(key);
                store.put(key, content.clone());
            }

            @Override
            public InputStream getStream(String key) {
                return new ByteArrayInputStream(store.getOrDefault(key, new byte[0]));
            }

            @Override
            public byte[] getRange(String key, long offset, long length) {
                byte[] bytes = store.getOrDefault(key, new byte[0]);
                int from = (int) Math.min(Math.max(0L, offset), bytes.length);
                int to = (int) Math.min(bytes.length, (long) from + Math.max(0L, length));
                return Arrays.copyOfRange(bytes, from, to);
            }

            @Override
            public void delete(String key) {
                store.remove(key);
            }
        };
    }

    private static String findToolMessageContent(JsonNode requestBody, String toolCallId) {
        JsonNode messages = requestBody.path("messages");
        for (JsonNode msg : messages) {
            if ("tool".equals(msg.path("role").asText())
                    && toolCallId.equals(msg.path("tool_call_id").asText())) {
                return msg.path("content").asText();
            }
        }
        return null;
    }

    @Test
    void truncatedToolOutputPersistsRawAndSupportsRecallWithoutRetruncation() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_trunc_e2e_recall",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "截断回查测试", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run = seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id());

                    LlmProperties llmProps = TestProperties.llm()
                            .maxToolResultContextChars(1500)
                            .build();
                    ToolProperties toolProps = ToolProperties.defaults();
                    SessionHistoryRecallService recallService = new SessionHistoryRecallService(
                            ctx.sessionMapper(),
                            ctx.runMapper(),
                            ctx.conversationMessageMapper(),
                            ctx.executionMessageMapper(),
                            ctx.runToolCallMapper(),
                            ctx.appCtx().getBean(SessionContextEpisodeMapper.class),
                            toolProps);
                    BuiltinToolExecutor builtinExecutor = new BuiltinToolExecutor(
                            null,
                            (bCtx, args) -> ToolExecutionBridge.ToolExecutionResult.error("unused", "unused"),
                            recallService,
                            ctx.memoryService(),
                            toolProps);
                    ObjectMapper mapper = ctx.objectMapper();
                    String fullJson = buildCandidatesJson(40, 25, "TARGET_CAND_025_SPECIAL");
                    assertThat(fullJson.length()).isGreaterThan(5000);

                    List<Map<String, Object>> toolSpecs = List.of(
                            Map.of(
                                    "type", "function",
                                    "function", Map.of(
                                            "name", "fetch_candidates",
                                            "description", "查询候选人列表",
                                            "parameters", Map.of("type", "object"))),
                            Map.of(
                                    "type", "function",
                                    "function", Map.of(
                                            "name", "get_tool_call_result",
                                            "description", "回查工具原始输出",
                                            "parameters", Map.of("type", "object"))));

                    ToolExecutionBridge bridge = new StubToolBridge(toolSpecs, (toolRun, execCtx) -> {
                        if ("fetch_candidates".equals(execCtx.toolName())) {
                            return ToolExecutionBridge.ToolExecutionResult.ok(
                                    fullJson,
                                    Map.of("status", "ok", "truncated", false));
                        }
                        if ("get_tool_call_result".equals(execCtx.toolName())) {
                            try {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> args = mapper.readValue(execCtx.argumentsJson(), Map.class);
                                return builtinExecutor.execute(
                                        "get_tool_call_result",
                                        new BuiltinExecutionContext(
                                                execCtx.ownerId(),
                                                execCtx.sessionId(),
                                                null,
                                                List.of(),
                                                null,
                                                RetrievalOptions.DEFAULT),
                                        args);
                            } catch (Exception e) {
                                return ToolExecutionBridge.ToolExecutionResult.error("bad_args", e.getMessage());
                            }
                        }
                        return ToolExecutionBridge.ToolExecutionResult.error("unknown", "unknown");
                    });

                    ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                            List.of(),
                            List.of(),
                            List.of(new ToolCallSpec("call_fetch", "fetch_candidates", "{}")),
                            10,
                            5));
                    ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                            List.of(),
                            List.of(),
                            List.of(
                                    new ToolCallSpec(
                                            "call_recall_slice",
                                            "get_tool_call_result",
                                            "{\"tool_call_id\":\"call_fetch\",\"offset\":0,\"length\":3000}"),
                                    new ToolCallSpec(
                                            "call_recall_query",
                                            "get_tool_call_result",
                                            "{\"tool_call_id\":\"call_fetch\",\"query\":\"TARGET_CAND_025_SPECIAL\"}")),
                            10,
                            5));
                    ctx.openAiServer().enqueue(ResponseSpec.text("已核实目标候选人记录。"));

                    InMemorySnapshotStore snapshotStore = new InMemorySnapshotStore(ctx);
                    RunContextAssembler assembler = buildAssembler(ctx, llmProps, snapshotStore);
                    ToolRoundCoordinator coordinator = buildCoordinator(
                            ctx, bridge, assembler, snapshotStore, llmProps, null, null);
                    RunWorkerProperties workerProps = TestProperties.runWorker()
                            .cancelPollSeconds(0.1)
                            .toolConcurrency(1)
                            .build();
                    RunExecutor executor = new RunExecutor(
                            ctx.runMapper(),
                            ctx.runToolCallMapper(),
                            ctx.sessionMapper(),
                            ctx.conversationMessageMapper(),
                            ctx.executionMessageWriter(),
                            ctx.modelProfileService(),
                            ctx.openAiClient(),
                            bridge,
                            coordinator,
                            ctx.eventPublisher(),
                            ctx.autoTitleService(),
                            ctx.clock(),
                            workerProps,
                            llmProps,
                            toolProps,
                            ctx.subagentRunCoordinator(),
                            assembler,
                            ctx.reasoningService(),
                            ctx.transactionTemplate(),
                            new RunExecutionControlRegistry());

                    executor.execute(run, false);

                    assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("run_1").getStatus());

                    ExecutionMessageEntity storedToolMsg = ctx.executionMessageMapper().selectOne(
                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                    .eq(ExecutionMessageEntity::getRunId, "run_1")
                                    .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.TOOL)
                                    .eq(ExecutionMessageEntity::getProtocolToolCallId, "call_fetch"));
                    assertThat(MessageModels.extractText(storedToolMsg.getParts())).isEqualTo(fullJson);

                    List<String> recordedBodies = ctx.openAiServer().requestBodies();
                    assertThat(recordedBodies.size()).isGreaterThanOrEqualTo(3);

                    JsonNode round2Req = mapper.readTree(recordedBodies.get(1));
                    String round2FetchContent = findToolMessageContent(round2Req, "call_fetch");
                    assertThat(round2FetchContent).isNotNull();
                    assertThat(round2FetchContent.length()).isLessThanOrEqualTo(1500);
                    assertThat(round2FetchContent).contains("get_tool_call_result(tool_call_id=\"call_fetch\")");

                    JsonNode round3Req = mapper.readTree(recordedBodies.get(2));
                    String sliceContent = findToolMessageContent(round3Req, "call_recall_slice");
                    String queryContent = findToolMessageContent(round3Req, "call_recall_query");
                    assertThat(sliceContent).isNotNull();
                    assertThat(sliceContent.length()).isGreaterThan(1500);
                    assertThat(queryContent).isNotNull();
                    assertThat(queryContent).contains("TARGET_CAND_025_SPECIAL");
                });
    }

    @Test
    void sandboxOffloadedStructuredListCanBeReadViaSessionFileService() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_trunc_e2e_offload",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_off", "usr_1", "外置测试", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_off", "ses_off", "usr_1",
                            RunStatus.RUNNING, NOW);
                    ctx.jdbc().update(
                            "UPDATE runs SET worker_id = ?, execution_epoch = ?, lease_expires_at = ? WHERE id = ?",
                            "worker-it",
                            1L,
                            java.sql.Timestamp.from(NOW.plusSeconds(300)),
                            "run_off");
                    RunEntity run = ctx.runMapper().selectById("run_off");

                    Map<String, byte[]> store = new ConcurrentHashMap<>();
                    ObjectStorageService storage = inMemoryStorage(store);
                    SessionFileService fileService = new SessionFileService(
                            ctx.sessionFileMapper(), ctx.sessionMapper(), storage,
                            ctx.transactionTemplate(), ctx.clock());
                    SandboxExecutionClient remoteAvailableClient = new SandboxExecutionClient() {
                        @Override
                        public SandboxExecutionResult execute(SandboxExecutionRequest request) {
                            throw new UnsupportedOperationException("not needed");
                        }

                        @Override
                        public boolean isRemote() {
                            return true;
                        }
                    };
                    SandboxProperties sandboxProps = new SandboxProperties(
                            SandboxMode.REMOTE, "http://localhost:0", "tok", true, true,
                            30, 180, 1024, 1024, 1024, 10, 1024 * 1024);
                    SandboxToolExecutor sandboxExecutor = new SandboxToolExecutor(
                            sandboxProps, remoteAvailableClient, ctx.sessionFileMapper(), fileService, storage);
                    assertTrue(sandboxExecutor.isAvailable());

                    StringBuilder csv = new StringBuilder("candidate_id,stage,notes\n");
                    for (int i = 1; i <= 40; i++) {
                        csv.append("CAND-").append(String.format("%03d", i))
                                .append(",终面,").append("结构化评估内容".repeat(8)).append("\n");
                    }
                    String rawCsv = csv.toString();

                    LlmProperties llmProps = TestProperties.llm()
                            .maxToolResultContextChars(1000)
                            .build();
                    ToolExecutionBridge bridge = new StubToolBridge(List.of(), (r, c) ->
                            ToolExecutionBridge.ToolExecutionResult.ok(
                                    rawCsv, Map.of("status", "ok", "truncated", false)));
                    RunContextAssembler assembler = buildAssembler(ctx, llmProps, null);
                    ToolRoundCoordinator coordinator = buildCoordinator(
                            ctx, bridge, assembler, null, llmProps, fileService, sandboxExecutor);

                    List<LlmMessage> messages = new ArrayList<>();
                    messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
                    messages.add(LlmMessage.ofText(LlmRole.USER, "export csv"));
                    LlmStreamResult llmResult = new LlmStreamResult(
                            "",
                            "",
                            List.of(new LlmToolCall("call_csv", "export_candidates", "{}")),
                            LlmFinishReason.TOOL_CALLS,
                            new LlmUsage(10, 5, 15));

                    ToolRoundOutcome outcome = coordinator.executeRound(
                            run, llmResult, messages, 1, ToolOptions.DEFAULT, new ToolFailureCircuitBreaker(2, 3));
                    assertEquals(ToolRoundOutcome.CONTINUE, outcome);

                    String toolContent = messages.get(messages.size() - 1).plainText();
                    assertThat(toolContent).contains("[沙箱只读文件已外置] file_id=");
                    Matcher matcher = FILE_ID_PATTERN.matcher(toolContent);
                    assertTrue(matcher.find());
                    String fileId = matcher.group(1);

                    BuiltinToolExecutor builtinExecutor = new BuiltinToolExecutor(
                            fileService,
                            (bCtx, args) -> ToolExecutionBridge.ToolExecutionResult.error("unused", "unused"),
                            null,
                            ctx.memoryService(),
                            ToolProperties.defaults());
                    ToolExecutionBridge.ToolExecutionResult readRes = builtinExecutor.execute(
                            "read_session_file",
                            new BuiltinExecutionContext(
                                    "usr_1", "ses_off", null, List.of(), null, RetrievalOptions.DEFAULT),
                            Map.of("file_id", fileId));
                    assertTrue(
                            readRes.success(),
                            "read_session_file failed: errorCode=" + readRes.errorCode()
                                    + ", output=" + readRes.outputText());
                    assertEquals(rawCsv, readRes.outcome().get("data") instanceof Map<?, ?> data
                            ? data.get("content")
                            : null);
                });
    }

    @Test
    void suspendAndResumePreservesTruncationAndRecallExemptionAcrossSnapshotAndDbFallback() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_trunc_e2e_resume",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_res", "usr_1", "恢复测试", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run = seedRunningRun(ctx, "run_res", "ses_res", "usr_1", profile.id());
                    SessionEntity session = ctx.sessionMapper().selectById("ses_res");
                    RuntimeModelProfile runtime = ctx.modelProfileService().resolveRuntimeCredentials(profile.id());

                    String bigNormal = "NORMAL_DATA_".repeat(350);
                    String bigRecall = "RECALL_DATA_".repeat(350);
                    assertThat(bigNormal.length()).isGreaterThan(3500);
                    assertThat(bigRecall.length()).isGreaterThan(3500);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_call_1",
                            "ses_res",
                            "run_res",
                            1L,
                            "assistant",
                            "[{\"type\":\"tool_calls\",\"tool_calls\":["
                                    + "{\"id\":\"call_norm\",\"type\":\"function\",\"function\":{\"name\":\"fetch_candidates\",\"arguments\":\"{}\"}},"
                                    + "{\"id\":\"call_rec\",\"type\":\"function\",\"function\":{\"name\":\"get_tool_call_result\",\"arguments\":\"{}\"}}"
                                    + "]}]",
                            NOW);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_res_norm",
                            "ses_res",
                            "run_res",
                            2L,
                            "tool",
                            "call_norm",
                            "[{\"type\":\"text\",\"text\":\"" + bigNormal + "\"}]",
                            NOW);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_res_rec",
                            "ses_res",
                            "run_res",
                            3L,
                            "tool",
                            "call_rec",
                            "[{\"type\":\"text\",\"text\":\"" + bigRecall + "\"}]",
                            NOW);

                    LlmProperties llmProps = TestProperties.llm()
                            .maxToolResultContextChars(1000)
                            .build();
                    InMemorySnapshotStore snapshotStore = new InMemorySnapshotStore(ctx);
                    RunContextAssembler assembler = buildAssembler(ctx, llmProps, snapshotStore);

                    // 路径 A：无快照，全量从 DB 重建
                    AssembledContext fromDb = assembler.assembleInitialContext(
                            run, runtime, session, RunExecutionOptions.PromptOptions.DEFAULT,
                            List.of(), CompressionEventListener.NOOP, true);
                    String dbNorm = findLlmToolText(fromDb.messages(), "call_norm");
                    String dbRec = findLlmToolText(fromDb.messages(), "call_rec");
                    assertThat(dbNorm).isNotNull();
                    assertThat(dbNorm.length()).isLessThanOrEqualTo(1000);
                    assertThat(dbNorm).contains("已省略");
                    assertThat(dbRec).isEqualTo(bigRecall);

                    // 路径 B：快照覆盖到 call_msg_seq=1，增量追加 seq 2 与 3
                    List<LlmMessage> snapMessages = List.of(
                            LlmMessage.ofText(LlmRole.SYSTEM, "sys"),
                            LlmMessage.ofText(LlmRole.USER, "q"),
                            LlmMessage.ofAssistantToolCalls(
                                    "",
                                    List.of(
                                            new LlmToolCall("call_norm", "fetch_candidates", "{}"),
                                            new LlmToolCall("call_rec", "get_tool_call_result", "{}"))));
                    snapshotStore.save(new RunContextSnapshotStore.RunContextSnapshot(
                            RunContextSnapshotStore.SCHEMA_VERSION,
                            "run_res",
                            1L,
                            run.getContextCutoffSequence(),
                            1L,
                            2,
                            snapMessages,
                            NOW,
                            null));

                    AssembledContext fromSnap = assembler.assembleInitialContext(
                            run, runtime, session, RunExecutionOptions.PromptOptions.DEFAULT,
                            List.of(), CompressionEventListener.NOOP, true);
                    String snapNorm = findLlmToolText(fromSnap.messages(), "call_norm");
                    String snapRec = findLlmToolText(fromSnap.messages(), "call_rec");
                    assertThat(snapNorm).isNotNull();
                    assertThat(snapNorm.length()).isLessThanOrEqualTo(1000);
                    assertThat(snapNorm).contains("已省略");
                    assertThat(snapRec).isEqualTo(bigRecall);
                });
    }

    @Test
    void llmPropertiesValidatesAndAppliesMaxToolResultContextChars() throws Exception {
        LlmProperties zeroFallback = TestProperties.llm().maxToolResultContextChars(0).build();
        assertEquals(16_000, zeroFallback.maxToolResultContextChars());

        LlmProperties belowMinFallback = TestProperties.llm().maxToolResultContextChars(499).build();
        assertEquals(16_000, belowMinFallback.maxToolResultContextChars());

        LlmProperties custom = TestProperties.llm().maxToolResultContextChars(2000).build();
        assertEquals(2000, custom.maxToolResultContextChars());

        RunIntegrationTestSupport.withIsolatedPg(
                "run_trunc_prop_apply",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_cfg", "usr_1", "配置测试", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_cfg", "ses_cfg", "usr_1",
                            RunStatus.RUNNING, NOW);
                    String raw3k = "CFG_ITEM_".repeat(350);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_cfg_tool",
                            "ses_cfg",
                            "run_cfg",
                            1L,
                            "tool",
                            "call_cfg",
                            "[{\"type\":\"text\",\"text\":\"" + raw3k + "\"}]",
                            NOW);

                    RunContextAssembler assembler = buildAssembler(ctx, custom, null);
                    List<LlmMessage> messages = new ArrayList<>();
                    assembler.appendPersistedExecutionMessagesAfter(
                            "run_cfg", messages, false, 0L, java.util.Set.of(), true);

                    String restored = findLlmToolText(messages, "call_cfg");
                    assertThat(restored).isNotNull();
                    assertThat(restored.length()).isLessThanOrEqualTo(2000);
                    assertThat(restored.length()).isGreaterThan(1500);
                    assertThat(restored).contains("已省略");
                });
    }

    private static String findLlmToolText(List<LlmMessage> messages, String toolCallId) {
        for (LlmMessage msg : messages) {
            if (msg.role() == LlmRole.TOOL && toolCallId.equals(msg.toolCallId())) {
                return msg.plainText();
            }
        }
        return null;
    }
}
