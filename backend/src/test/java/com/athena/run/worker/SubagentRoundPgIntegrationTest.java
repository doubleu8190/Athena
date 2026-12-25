package com.athena.run.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.enums.SecretPurpose;
import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunSnapshotMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunService;
import com.athena.run.service.SubagentProjectionService;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.security.crypto.SecretCipher;
import com.athena.session.mapper.SessionMapper;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.tool.runtime.AthenaToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolProvider;
import com.athena.tool.runtime.ToolRetryPolicy;
import com.athena.tool.runtime.ToolRunView;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class SubagentRoundPgIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");

    @Test
    void timeoutRollsBackAndCanRetryWhenChildCleanupFails() throws Exception {
        withDatabase(fixture -> {
            String childId = dispatch(fixture).subRunIds().getFirst();
            fixture.jdbc().update("UPDATE runs SET status = 'waiting_for_user_action' WHERE id = ?", childId);
            fixture.jdbc().update(
                    "UPDATE runs SET execution_deadline_at = clock_timestamp() - INTERVAL '1 second' WHERE id = 'parent'");
            fixture.jdbc().execute("""
                    ALTER TABLE runs ADD CONSTRAINT test_child_cancellation CHECK (status <> 'cancelled')
                    """);

            assertThatThrownBy(() -> fixture.scheduler().failTimedOutRuns())
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.RUNNING);
            assertThat(fixture.runs().selectStatusById(childId)).isEqualTo(RunStatus.WAITING_FOR_USER_ACTION);
            assertThat(fixture.calls().selectById("dispatch").getStatus()).isEqualTo(RunToolCallStatus.EXECUTING);

            fixture.jdbc().execute("ALTER TABLE runs DROP CONSTRAINT test_child_cancellation");
            assertThat(fixture.scheduler().failTimedOutRuns())
                    .extracting(RunEntity::getId).containsExactly("parent");
            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.FAILED);
            assertThat(fixture.runs().selectStatusById(childId)).isEqualTo(RunStatus.CANCELLED);
            assertThat(fixture.calls().selectById("dispatch").getStatus()).isEqualTo(RunToolCallStatus.CANCELLED);
        });
    }

    @Test
    void leaseExpiredRunFailsWithWorkerLostAndStopsChildrenAndActiveTools() throws Exception {
        withDatabase(fixture -> {
            String childId = dispatch(fixture).subRunIds().getFirst();
            fixture.jdbc().update("UPDATE run_tool_calls SET status = 'executing' WHERE id = 'interrupted'");
            fixture.jdbc().update(
                    "UPDATE runs SET lease_expires_at = clock_timestamp() - INTERVAL '1 second',"
                            + " execution_deadline_at = clock_timestamp() + INTERVAL '60 seconds' WHERE id = 'parent'");

            List<RunEntity> failed = fixture.scheduler().failLeaseExpiredRuns();
            assertThat(failed).extracting(RunEntity::getId).containsExactly("parent");

            RunEntity parent = fixture.runs().selectById("parent");
            assertThat(parent.getStatus()).isEqualTo(RunStatus.FAILED);
            assertThat(parent.getErrorCode()).isEqualTo("run_worker_lost");
            assertThat(parent.getWorkerId()).isNull();
            assertThat(parent.getLeaseExpiresAt()).isNull();
            assertThat(fixture.runs().selectStatusById(childId)).isEqualTo(RunStatus.CANCELLED);
            assertThat(fixture.calls().selectById("dispatch").getStatus()).isEqualTo(RunToolCallStatus.CANCELLED);
            assertThat(fixture.calls().selectById("interrupted").getStatus()).isEqualTo(RunToolCallStatus.UNKNOWN);
        });
    }

    @Test
    void deadlineExceededStopsLeaseRenewalAndFailsActiveRunEvenBeforeLeaseExpires() throws Exception {
        withDatabase(fixture -> {
            RunEntity parent = fixture.runs().claimNextQueuedRun("worker_alive", 300, 60);
            assertThat(parent.getExecutionEpoch()).isEqualTo(1L);

            fixture.jdbc().update(
                    "UPDATE runs SET lease_expires_at = clock_timestamp() + INTERVAL '300 seconds',"
                            + " execution_deadline_at = clock_timestamp() - INTERVAL '1 second' WHERE id = 'parent'");
            assertThat(fixture.runs().renewLease("parent", "worker_alive", 1L, 30))
                    .isZero();

            assertThat(fixture.runs().markCompletedIfOwner("parent", "worker_alive", 1L, null, null)).isZero();
            assertThat(fixture.scheduler().failLeaseExpiredRuns()).isEmpty();
            assertThat(fixture.scheduler().failTimedOutRuns())
                    .extracting(RunEntity::getId)
                    .containsExactly("parent");

            RunEntity updated = fixture.runs().selectById("parent");
            assertThat(updated.getStatus()).isEqualTo(RunStatus.FAILED);
            assertThat(updated.getErrorCode()).isEqualTo("run_execution_timeout");
            assertThat(updated.getWorkerId()).isNull();
            assertThat(updated.getLeaseExpiresAt()).isNull();
        });
    }

    @Test
    void leaseExpiredPreventsLeaseRenewal() throws Exception {
        withDatabase(fixture -> {
            RunEntity parent = fixture.runs().claimNextQueuedRun("worker_alive", 30, 60);
            assertThat(parent.getExecutionEpoch()).isEqualTo(1L);
            fixture.jdbc().update(
                    "UPDATE runs SET lease_expires_at = clock_timestamp() - INTERVAL '1 second' WHERE id = 'parent'");
            assertThat(fixture.runs().renewLease("parent", "worker_alive", 1L, 30)).isZero();
        });
    }

    @Test
    void toolFailureClosesQueuedChildAndMarksInterruptedCallUnknown() throws Exception {
        withDatabase(fixture -> {
            PreDispatchOutcome dispatched = dispatch(fixture);
            RunEntity parent = fixture.runs().selectById("parent");
            fixture.jdbc().update("UPDATE run_tool_calls SET status = 'cancelled' WHERE id = 'interrupted'");
            fixture.jdbc().update("INSERT INTO tool_effects(call_id) VALUES ('deferred')");
            fixture.executor().execute(parent, false);

            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.FAILED);
            assertThat(fixture.runs().selectStatusById(dispatched.subRunIds().getFirst()))
                    .isEqualTo(RunStatus.CANCELLED);
            assertThat(fixture.calls().selectById("dispatch").getErrorCode()).isEqualTo("parent_run_failed");
            assertThat(fixture.calls().selectById("deferred").getStatus())
                    .isEqualTo(RunToolCallStatus.UNKNOWN);
            assertThat(fixture.runs().claimNextQueuedRun("another_worker", 5, 30)).isNull();
        });
    }

    @Test
    void mixedApprovalRoundPersistsBothCallsAndCancellationClosesThem() throws Exception {
        withDatabase(fixture -> {
            RunEntity parent = fixture.runs().claimNextQueuedRun("worker_old", 20, 60);
            var round = new LlmStreamResult("", "", List.of(
                    new LlmToolCall("regular", "memory_search", "{\"value\":19}"),
                    new LlmToolCall("approval", "memory_delete", "{\"value\":20}")),
                    LlmFinishReason.TOOL_CALLS, null);

            assertThat(fixture.tools().executeRound(new ToolRoundCoordinator.ToolRoundRequest(
                    parent, round, new ArrayList<>(), 0, ToolOptions.DEFAULT,
                    ToolFailureCircuitBreaker.from(ToolRetryPolicy.defaults()), 0, null, null)))
                    .isEqualTo(ToolRoundOutcome.WAITING_FOR_USER_ACTION);
            assertThat(fixture.calls().selectApprovedCalls("parent"))
                    .extracting(RunToolCallEntity::getProtocolToolCallId).containsExactly("regular");
            assertThat(fixture.calls().selectPendingApprovals("parent"))
                    .extracting(RunToolCallEntity::getProtocolToolCallId).containsExactly("approval");

            var cancelled = fixture.transactions().execute(
                    status -> fixture.service().cancelRun("session", "owner", "parent"));
            assertThat(cancelled.status()).isEqualTo(RunStatus.CANCELLED);
            assertThat(fixture.calls().listAfterOrdinal("parent", "session", 0L, 10))
                    .extracting(RunToolCallEntity::getStatus)
                    .containsExactly(RunToolCallStatus.CANCELLED, RunToolCallStatus.CANCELLED);
            assertThat(fixture.jdbc().queryForList("SELECT call_id FROM tool_effects", String.class))
                    .isEmpty();
        });
    }

    @Test
    void subagentToolExecutionAndImmediateFailureNotifyParentRun() throws Exception {
        withDatabase(fixture -> {
            String childId = dispatch(fixture).subRunIds().getFirst();
            RunEntity child = fixture.runs().claimNextQueuedRun("worker_sub", 30, 60);
            assertThat(child).isNotNull();
            assertThat(child.getId()).isEqualTo(childId);
            assertThat(child.isSubagent()).isTrue();

            var round = new LlmStreamResult("", "", List.of(
                    new LlmToolCall("sub_ok", "memory_search", "{\"value\":1}"),
                    new LlmToolCall("sub_missing", "nonexistent_tool", "{}")),
                    LlmFinishReason.TOOL_CALLS, null);

            assertThat(fixture.tools().executeRound(new ToolRoundCoordinator.ToolRoundRequest(
                    child, round, new ArrayList<>(), 0, ToolOptions.DEFAULT,
                    ToolFailureCircuitBreaker.from(ToolRetryPolicy.defaults()), 0, null, null)))
                    .isEqualTo(ToolRoundOutcome.CONTINUE);

            List<String> payloads = fixture.jdbc().queryForList(
                    "SELECT payload::text FROM run_events"
                            + " WHERE run_id = 'parent' AND type = 'subagent_status_changed'"
                            + " ORDER BY sequence ASC",
                    String.class);
            long childNotifications = payloads.stream()
                    .filter(payload -> payload != null && payload.contains(childId))
                    .count();
            // 1 次工具开始执行 + 1 次工具完成落盘 + 1 次不存在工具即时失败落盘
            assertThat(childNotifications).isGreaterThanOrEqualTo(3);
        });
    }

    private static PreDispatchOutcome dispatch(Fixture fixture) {
        RunEntity parent = fixture.runs().claimNextQueuedRun("worker_old", 1, 60);
        ModelSnapshot snapshot = new ModelSnapshot(
                "profile", "provider", "standard_openai", LlmProtocol.CHAT_COMPLETIONS,
                "测试配置", "test-model", "测试", false, 1, 8192,
                TokenizerEncoding.CL100K_BASE, true, true, false, 512, 10, 60, 1, 0.0);
        parent.setModelSnapshot(snapshot);
        String messageId = fixture.messages().writeParts(
                null, "session", "parent", ExecutionMessageRole.ASSISTANT,
                List.of(MessagePart.toolCalls(List.of(
                        OpenAiToolCall.function("dispatch", "dispatch_subagents", "{}"),
                        OpenAiToolCall.function("deferred", "memory_search", "{\"value\":19}"),
                        OpenAiToolCall.function("interrupted", "memory_search", "{\"value\":20}")))),
                null, null, NOW);
        SubagentEntity subagent = new SubagentEntity();
        subagent.setId("subagent");
        subagent.setName("测试子智能体");
        subagent.setSlug("test_subagent");
        subagent.setSystemPrompt("测试任务");
        PreparedSubagentDispatch prepared = PreparedSubagentDispatch.ok(
                subagent, snapshot, List.of(), "执行任务", "测试");
        return fixture.coordinator().dispatchSubRuns(parent, 1L,
                List.of(new PendingSubagentDispatch(
                        toolCall("dispatch", "dispatch_subagents", messageId, 1L), prepared)),
                List.of(toolCall("deferred", "memory_search", messageId, 2L),
                        toolCall("interrupted", "memory_search", messageId, 3L)));
    }

    private static RunToolCallEntity toolCall(String id, String name, String messageId, long ordinal) {
        RunToolCallEntity call = new RunToolCallEntity();
        call.setId(id);
        call.setRunId("parent");
        call.setSessionId("session");
        call.setProtocolToolCallId(id);
        call.setFunctionName(name);
        call.setCallMessageId(messageId);
        call.setExecutionEpoch(1L);
        call.setOrdinal(ordinal);
        call.setRoundNo(0L);
        call.setRequiresApproval(false);
        return call;
    }

    private static void withDatabase(Scenario scenario) throws Exception {
        YamlPropertiesFactoryBean config = new YamlPropertiesFactoryBean();
        config.setResources(new ClassPathResource("application.yml"));
        var defaults = config.getObject();
        var environment = new StandardEnvironment();
        String url = environment.resolveRequiredPlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = environment.resolveRequiredPlaceholders(defaults.getProperty("spring.datasource.username"));
        String password = environment.resolveRequiredPlaceholders(defaults.getProperty("spring.datasource.password"));
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        String schema = "subagent_round_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var dataSource = new DriverManagerDataSource(
                    url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public",
                    user, password);
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();
            var jdbc = new JdbcTemplate(dataSource);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            String encryptionKey = Base64.getEncoder().encodeToString(new byte[32]);
            var mcpProperties = TestProperties.mcp().secretKey(encryptionKey).secretKeyVersion(1).build();
            var runWorkerProperties = RunWorkerProperties.defaults();
            var llmProperties = LlmProperties.defaults();
            var toolProperties = ToolProperties.defaults();
            var runStreamProperties = RunStreamProperties.defaults();
            var cipher = SecretCipher.fromEncodedKey(encryptionKey, 1);
            seed(jdbc, transactions, cipher.seal("provider", SecretPurpose.LLM_PROVIDER_API_KEY, Map.of("api_key", "test-key")));

            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            List.of(
                    RunMapper.class, RunToolCallMapper.class, RunEventMapper.class,
                    RunInputRequestMapper.class, RunReasoningMapper.class, RunSnapshotMapper.class, ExecutionMessageMapper.class,
                    ConversationMessageMapper.class,
                    SessionMapper.class, LlmModelProfileVersionMapper.class, LlmProviderMapper.class)
                    .forEach(configuration::addMapper);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            factory.setConfiguration(configuration);
            var sql = new SqlSessionTemplate(factory.getObject());
            var runs = sql.getMapper(RunMapper.class);
            var calls = sql.getMapper(RunToolCallMapper.class);
            var executions = sql.getMapper(ExecutionMessageMapper.class);
            var messages = new ExecutionMessageWriter(executions, transactions);
            var snapshots = new RunSnapshotService(sql.getMapper(RunSnapshotMapper.class));
            Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
            var events = new RunEventPublisher(
                    runs, sql.getMapper(RunEventMapper.class), null,
                    clock, runStreamProperties);
            var inputs = sql.getMapper(RunInputRequestMapper.class);
            var snapshotStore = new RunContextSnapshotStore(null, clock, runWorkerProperties);
            var controlRegistry = new RunExecutionControlRegistry();
            var coordinator = new SubagentRunCoordinator(
                    runs, calls, inputs, executions, messages,
                    null, null, null, events, clock, transactions, snapshots,
                    snapshotStore, runWorkerProperties);
            var service = new RunService(
                    null, runs, null, null, inputs, calls, null, messages, null, null, events, clock,
                    null, new SubagentProjectionService(
                            runs, calls, inputs, null, null, snapshots,
                            sql.getMapper(RunReasoningMapper.class), executions),
                    coordinator, null, null, snapshots, snapshotStore);
            var modelProfiles = new ModelProfileService(
                    sql.getMapper(LlmModelProfileVersionMapper.class),
                    sql.getMapper(LlmProviderMapper.class),
                    null, null, null, null, null, mcpProperties, llmProperties, clock);
            var bridge = new AthenaToolExecutionBridge(List.of(new RecordingTool(jdbc)), new RunEntityToolRunResolver(runs, snapshots));
            var contexts = new RunContextAssembler(
                    null, null, executions, calls, null, null, null, null, modelProfiles,
                    null, null, clock, null, null, null, snapshotStore, llmProperties, transactions);
            var tools = new ToolRoundCoordinator(
                    runs, calls,
                    sql.getMapper(com.athena.run.mapper.RunInputRequestMapper.class),
                    sql.getMapper(com.athena.message.mapper.ConversationMessageMapper.class),
                    sql.getMapper(SessionMapper.class),
                    messages, bridge, events, coordinator, contexts,
                    snapshotStore,
                    clock, runWorkerProperties, llmProperties, transactions, null, null, controlRegistry);
            var executor = new RunExecutor(
                    runs, calls, sql.getMapper(SessionMapper.class), null, messages, modelProfiles, null,
                    bridge, tools, events, null, clock, runWorkerProperties,
                    llmProperties, toolProperties, coordinator, contexts, null, transactions, controlRegistry);
            var scheduler = new RunWorkerScheduler(
                    runs, executor, runWorkerProperties, coordinator, null, events, snapshots, transactions,
                    calls, sql.getMapper(com.athena.run.mapper.RunInputRequestMapper.class),
                    snapshotStore, controlRegistry);
            scenario.run(new Fixture(
                    jdbc, runs, calls, messages, coordinator, tools, service, transactions, executor, scheduler));
        } finally {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static void seed(
            JdbcTemplate jdbc, TransactionTemplate transactions, SecretCipher.SealedSecrets secrets) {
        transactions.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO users(id,status,auth_provider,created_at,updated_at) VALUES('owner','active','mock',now(),now())");
            jdbc.update("INSERT INTO sessions(id,owner_id,created_at,updated_at) VALUES('session','owner',now(),now())");
            jdbc.update("""
                    INSERT INTO llm_providers(
                        id,name,driver_key,base_url,api_key_ciphertext,api_key_nonce,
                        api_key_encryption_key_version,enabled,created_at,updated_at)
                    VALUES('provider','测试供应商','standard_openai','http://localhost',?,?,?,true,now(),now())
                    """, secrets.ciphertext(), secrets.nonce(), secrets.keyVersion());
            jdbc.update("""
                    INSERT INTO llm_model_profile_versions(
                        id,provider_id,name,protocol,base_url,model,context_window_tokens,tokenizer_encoding,
                        max_output_tokens,request_timeout_seconds,execution_timeout_seconds,max_concurrency,
                        created_at,updated_at)
                    VALUES('profile','provider','测试','chat_completions','http://localhost','test-model',
                           8192,'cl100k_base',512,10,60,1,now(),now())
                    """);
            jdbc.update("""
                    INSERT INTO runs(id,session_id,owner_id,status,trigger_message_id,context_cutoff_sequence,
                        model_profile_id,main_prompt_version_id,
                        queued_at,created_at,updated_at)
                    VALUES('parent','session','owner','queued','trigger',0,'profile',
                        'sysprompt_main_initial',
                        TIMESTAMPTZ '2026-12-11 23:59:59Z',now(),now())
                    """);
            jdbc.update("""
                    INSERT INTO conversation_messages(id,session_id,role,status,sequence,parts,run_id,
                        context_turn_id,created_at,metadata)
                    VALUES('trigger','session','user','completed',1,'[]','parent','turn',now(),'{}')
                    """);
            jdbc.execute("CREATE TABLE tool_effects (call_id text PRIMARY KEY)");
        });
    }

    private record Fixture(
            JdbcTemplate jdbc, RunMapper runs, RunToolCallMapper calls, ExecutionMessageWriter messages,
            SubagentRunCoordinator coordinator, ToolRoundCoordinator tools, RunService service,
            TransactionTemplate transactions, RunExecutor executor, RunWorkerScheduler scheduler) {}

    @FunctionalInterface
    private interface Scenario {
        void run(Fixture fixture);
    }

    private record RecordingTool(JdbcTemplate jdbc) implements ToolProvider {

        @Override
        public int order() {
            return 0;
        }

        @Override
        public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
            return List.of();
        }

        @Override
        public boolean supports(String name) {
            return "memory_search".equals(name) || "memory_delete".equals(name);
        }

        @Override
        public PreparedToolCall prepare(
                ToolRunView run,
                ToolExecutionContext context,
                boolean subagent,
                Set<String> allowedTools,
                boolean enforceRunPolicy) {
            return PreparedToolCall.ready(
                    context.toolName(), "test_tool", "builtin", "memory_delete".equals(context.toolName()), false,
                    ToolExecutionBridge.ToolInterceptTarget.BUILTIN, Map.of(), null,
                    (execution, timeout) -> {
                        jdbc.update("INSERT INTO tool_effects(call_id) VALUES (?)", execution.protocolToolCallId());
                        return new ToolExecutionResult(true, execution.argumentsJson(), null, Map.of(), false);
                    });
        }
    }
}
