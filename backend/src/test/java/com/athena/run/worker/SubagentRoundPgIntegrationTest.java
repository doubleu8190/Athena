package com.athena.run.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.enums.SecretPurpose;
import com.athena.config.AthenaProperties;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.enums.ExecutionMessageRole;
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
import com.athena.run.mapper.RunSnapshotMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunSnapshotModels.RunUsage;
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
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class SubagentRoundPgIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");

    @Test
    void reclaimedWorkerExecutesDeferredToolAndJoinsChildWithoutReplayingInterruptedTool() throws Exception {
        withDatabase(fixture -> {
            PreDispatchOutcome dispatched = dispatch(fixture);
            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.RUNNING);
            assertThat(fixture.calls().selectApprovedCalls("parent"))
                    .extracting(RunToolCallEntity::getProtocolToolCallId)
                    .containsExactly("deferred", "interrupted");
            fixture.jdbc().update("""
                    UPDATE run_tool_calls SET status = 'executing' WHERE id = 'interrupted'
                    """);

            fixture.jdbc().update("""
                    UPDATE runs SET status = 'queued', worker_id = NULL, lease_expires_at = NULL, queued_at = ?
                    WHERE id = 'parent'
                    """, java.sql.Timestamp.from(NOW.plusSeconds(2)));
            RunEntity child = fixture.runs().claimNextQueuedRun(
                    "worker_child", NOW.plusSeconds(2), NOW.plusSeconds(40), NOW.plusSeconds(60));
            assertThat(child.getId()).isEqualTo(dispatched.subRunIds().getFirst());
            RunEntity resumed = fixture.runs().claimNextQueuedRun(
                    "worker_new", NOW.plusSeconds(2), NOW.plusSeconds(40), NOW.plusSeconds(60));
            assertThat(resumed.getId()).isEqualTo("parent");
            assertThat(resumed.getExecutionEpoch()).isEqualTo(2L);
            assertThat(fixture.runs().lockActiveLeaseOwner("parent", "worker_old", 1L)).isNull();

            fixture.executor().execute(resumed);
            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.WAITING_FOR_SUBAGENTS);
            assertThat(fixture.calls().selectById("interrupted").getStatus())
                    .isEqualTo(RunToolCallStatus.UNKNOWN);
            assertThat(fixture.jdbc().queryForList("SELECT call_id FROM tool_effects", String.class))
                    .containsExactly("deferred");
            assertThat(fixture.calls().selectById("deferred").getStatus())
                    .isEqualTo(RunToolCallStatus.COMPLETED);

            assertThat(fixture.runs().markCompletedIfOwner(
                    child.getId(), "worker_child", 1L, null, RunUsage.EMPTY, NOW.plusSeconds(3)))
                    .isEqualTo(1);
            fixture.coordinator().onSubRunTerminal(child, RunStatus.COMPLETED, "子任务完成", null);

            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.QUEUED);
            assertThat(fixture.jdbc().queryForList("""
                    SELECT protocol_tool_call_id FROM execution_messages
                    WHERE run_id = 'parent' AND role = 'tool'
                    """, String.class)).containsExactlyInAnyOrder("dispatch", "deferred", "interrupted");
        });
    }

    @Test
    void reclaimedWorkerPairsCallsFromMessageCommittedBeforeDispatch() throws Exception {
        withDatabase(fixture -> {
            fixture.runs().claimNextQueuedRun("worker_old", NOW, NOW.plusSeconds(1), NOW.plusSeconds(60));
            String callMessage = fixture.messages().writeParts(
                    null, "session", "parent", ExecutionMessageRole.ASSISTANT,
                    List.of(MessagePart.toolCalls(List.of(
                            OpenAiToolCall.function("dispatch", "dispatch_subagents", "{}"),
                            OpenAiToolCall.function("deferred", "record_effect", "{}")))),
                    null, null, NOW);
            assertThat(fixture.calls().listProtocolToolCallIds("parent")).isEmpty();
            fixture.jdbc().update("""
                    UPDATE runs SET status = 'queued', worker_id = NULL, lease_expires_at = NULL, queued_at = ?
                    WHERE id = 'parent'
                    """, java.sql.Timestamp.from(NOW.plusSeconds(2)));
            RunEntity resumed = fixture.runs().claimNextQueuedRun(
                    "worker_new", NOW.plusSeconds(2), NOW.plusSeconds(30), NOW.plusSeconds(60));

            fixture.coordinator().recoverInterruptedTools(resumed, 2L);
            fixture.coordinator().recoverInterruptedTools(resumed, 2L);

            assertThat(fixture.calls().listAfterOrdinal("parent", "session", 0L, 10)).hasSize(2)
                    .allSatisfy(call -> {
                        assertThat(call.getCallMessageId()).isEqualTo(callMessage);
                        assertThat(call.getStatus()).isEqualTo(RunToolCallStatus.FAILED);
                        assertThat(call.getErrorCode()).isEqualTo("tool_execution_not_started");
                        assertThat(call.getResultMessageId()).isNotBlank();
                    });
            assertThat(fixture.jdbc().queryForList("""
                    SELECT protocol_tool_call_id FROM execution_messages
                    WHERE run_id = 'parent' AND role = 'tool'
                    """, String.class)).containsExactlyInAnyOrder("dispatch", "deferred");
            assertThat(fixture.runs().countByParentRunId("parent")).isZero();
            assertThat(fixture.jdbc().queryForList("SELECT call_id FROM tool_effects", String.class)).isEmpty();
        });
    }

    @Test
    void timeoutRollsBackAndCanRetryWhenChildCleanupFails() throws Exception {
        withDatabase(fixture -> {
            String childId = dispatch(fixture).subRunIds().getFirst();
            fixture.jdbc().update("UPDATE runs SET status = 'waiting_for_approval' WHERE id = ?", childId);
            fixture.jdbc().execute("""
                    ALTER TABLE runs ADD CONSTRAINT test_child_cancellation CHECK (status <> 'cancelled')
                    """);
            Instant timeout = NOW.plusSeconds(61);

            assertThatThrownBy(() -> fixture.scheduler().failTimedOutRuns(timeout))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.RUNNING);
            assertThat(fixture.runs().selectStatusById(childId)).isEqualTo(RunStatus.WAITING_FOR_APPROVAL);
            assertThat(fixture.calls().selectById("dispatch").getStatus()).isEqualTo(RunToolCallStatus.EXECUTING);

            fixture.jdbc().execute("ALTER TABLE runs DROP CONSTRAINT test_child_cancellation");
            assertThat(fixture.scheduler().failTimedOutRuns(timeout))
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
            Instant afterLeaseBeforeDeadline = NOW.plusSeconds(2);

            List<RunEntity> failed = fixture.scheduler().failLeaseExpiredRuns(afterLeaseBeforeDeadline);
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
            RunEntity parent = fixture.runs().claimNextQueuedRun(
                    "worker_alive", NOW, NOW.plusSeconds(300), NOW.plusSeconds(60));
            assertThat(parent.getExecutionEpoch()).isEqualTo(1L);

            Instant afterDeadlineBeforeLease = NOW.plusSeconds(61);
            assertThat(fixture.runs().renewLease(
                    "parent",
                    "worker_alive",
                    1L,
                    afterDeadlineBeforeLease,
                    afterDeadlineBeforeLease.plusSeconds(30)))
                    .isZero();

            assertThat(fixture.runs().markCompletedIfOwner(
                    "parent", "worker_alive", 1L, null, null, afterDeadlineBeforeLease)).isZero();
            assertThat(fixture.scheduler().failLeaseExpiredRuns(afterDeadlineBeforeLease)).isEmpty();
            assertThat(fixture.scheduler().failTimedOutRuns(afterDeadlineBeforeLease))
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
    void toolFailureClosesQueuedChildAndMarksInterruptedCallUnknown() throws Exception {
        withDatabase(fixture -> {
            PreDispatchOutcome dispatched = dispatch(fixture);
            RunEntity parent = fixture.runs().selectById("parent");
            fixture.jdbc().update("UPDATE run_tool_calls SET status = 'cancelled' WHERE id = 'interrupted'");
            fixture.jdbc().update("INSERT INTO tool_effects(call_id) VALUES ('deferred')");
            fixture.executor().execute(parent);

            assertThat(fixture.runs().selectStatusById("parent")).isEqualTo(RunStatus.FAILED);
            assertThat(fixture.runs().selectStatusById(dispatched.subRunIds().getFirst()))
                    .isEqualTo(RunStatus.CANCELLED);
            assertThat(fixture.calls().selectById("dispatch").getErrorCode()).isEqualTo("parent_run_failed");
            assertThat(fixture.calls().selectById("deferred").getStatus())
                    .isEqualTo(RunToolCallStatus.UNKNOWN);
            assertThat(fixture.runs().claimNextQueuedRun(
                    "another_worker", NOW, NOW.plusSeconds(5), NOW.plusSeconds(30))).isNull();
        });
    }

    @Test
    void mixedApprovalRoundPersistsBothCallsAndCancellationClosesThem() throws Exception {
        withDatabase(fixture -> {
            RunEntity parent = fixture.runs().claimNextQueuedRun(
                    "worker_old", NOW, NOW.plusSeconds(20), NOW.plusSeconds(60));
            var round = new StreamResult("", "", List.of(
                    new MergedToolCall("regular", "record_effect", "{\"value\":19}"),
                    new MergedToolCall("approval", "approve_effect", "{\"value\":20}")),
                    "tool_calls", null);

            assertThat(fixture.tools().executeRound(
                    parent, round, new ArrayList<>(), 0, ToolOptions.DEFAULT,
                    ToolFailureCircuitBreaker.from(ToolRetryPolicy.defaults())))
                    .isEqualTo(ToolRoundOutcome.WAITING_FOR_APPROVAL);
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

    private static PreDispatchOutcome dispatch(Fixture fixture) {
        RunEntity parent = fixture.runs().claimNextQueuedRun(
                "worker_old", NOW, NOW.plusSeconds(1), NOW.plusSeconds(60));
        ModelSnapshot snapshot = new ModelSnapshot(
                "profile", "测试配置", "test-model", "测试", false, 1, 8192,
                TokenizerEncoding.CL100K_BASE, true, true, false, 512, 10, 60, 1, 0.0);
        parent.setModelSnapshot(snapshot);
        String messageId = fixture.messages().writeParts(
                null, "session", "parent", ExecutionMessageRole.ASSISTANT,
                List.of(MessagePart.toolCalls(List.of(
                        OpenAiToolCall.function("dispatch", "dispatch_subagents", "{}"),
                        OpenAiToolCall.function("deferred", "record_effect", "{\"value\":19}"),
                        OpenAiToolCall.function("interrupted", "record_effect", "{\"value\":20}")))),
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
                List.of(toolCall("deferred", "record_effect", messageId, 2L),
                        toolCall("interrupted", "record_effect", messageId, 3L)));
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
        try (var context = new StaticApplicationContext()) {
            var dataSource = new DriverManagerDataSource(
                    url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public",
                    user, password);
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();
            var jdbc = new JdbcTemplate(dataSource);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            var properties = new AthenaProperties();
            String encryptionKey = Base64.getEncoder().encodeToString(new byte[32]);
            properties.getMcp().setSecretKey(encryptionKey);
            properties.getMcp().setSecretKeyVersion(1);
            var cipher = SecretCipher.fromEncodedKey(encryptionKey, 1);
            seed(jdbc, transactions, cipher.seal("profile", SecretPurpose.LLM_API_KEY, Map.of("api_key", "test-key")));

            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            List.of(
                    RunMapper.class, RunToolCallMapper.class, RunEventMapper.class,
                    RunInputRequestMapper.class, RunSnapshotMapper.class, ExecutionMessageMapper.class,
                    SessionMapper.class, LlmModelProfileVersionMapper.class)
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
                    runs, sql.getMapper(RunEventMapper.class), context.getBeanProvider(StringRedisTemplate.class),
                    clock, properties.getRunStream());
            var inputs = sql.getMapper(RunInputRequestMapper.class);
            var coordinator = new SubagentRunCoordinator(
                    runs, calls, inputs, executions, messages,
                    null, null, null, events, clock, transactions, snapshots,
                    null, properties.getWorkers().getRun());
            var service = new RunService(
                    null, runs, null, null, inputs, calls, null, messages, null, null, events, clock,
                    null, new SubagentProjectionService(runs, calls, inputs, null, null, snapshots),
                    coordinator, null, null, snapshots);
            var modelProfiles = new ModelProfileService(sql.getMapper(LlmModelProfileVersionMapper.class),
                    null, null, null, null, null, properties.getMcp(), properties.getLlm(), clock);
            var bridge = new AthenaToolExecutionBridge(List.of(new RecordingTool(jdbc)), new RunEntityToolRunResolver(runs, snapshots));
            var contexts = new RunContextAssembler(
                    null, null, executions, calls, null, null, null, null, modelProfiles,
                    null, null, clock, null, null, null, null, null, properties.getLlm(), transactions);
            var tools = new ToolRoundCoordinator(
                    runs, calls, messages, bridge, events, coordinator, contexts,
                    (com.athena.run.service.RunContextSnapshotStore) null,
                    clock, properties.getWorkers().getRun(), properties.getLlm(), transactions);
            var executor = new RunExecutor(
                    runs, calls, sql.getMapper(SessionMapper.class), null, messages, modelProfiles, null,
                    bridge, tools, events, null, clock, properties.getWorkers().getRun(),
                    properties.getLlm(), properties.getTool(), coordinator, contexts, null, transactions);
            var scheduler = new RunWorkerScheduler(
                    runs, executor, properties.getWorkers().getRun(), coordinator, null, events, snapshots, transactions);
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
                    INSERT INTO llm_model_profile_versions(
                        id,name,protocol,base_url,model,api_key_ciphertext,api_key_nonce,
                        api_key_encryption_key_version,context_window_tokens,tokenizer_encoding,
                        max_output_tokens,request_timeout_seconds,execution_timeout_seconds,max_concurrency,
                        created_at,updated_at)
                    VALUES('profile','测试','chat_completions','http://localhost','test-model',?,?,
                           ?,8192,'cl100k_base',512,10,60,1,now(),now())
                    """, secrets.ciphertext(), secrets.nonce(), secrets.keyVersion());
            jdbc.update("""
                    INSERT INTO runs(id,session_id,owner_id,status,trigger_message_id,context_cutoff_sequence,
                        model_profile_id,main_prompt_version_id,compression_prompt_version_id,
                        queued_at,created_at,updated_at)
                    VALUES('parent','session','owner','queued','trigger',0,'profile',
                        'sysprompt_main_initial','sysprompt_compression_initial',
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
            return "record_effect".equals(name) || "approve_effect".equals(name);
        }

        @Override
        public PreparedToolCall prepare(
                ToolRunView run, ToolExecutionContext context, boolean subagent, Set<String> allowedTools) {
            return PreparedToolCall.ready(
                    context.toolName(), "test_tool", "builtin", "approve_effect".equals(context.toolName()), false,
                    ToolExecutionBridge.ToolInterceptTarget.BUILTIN, Map.of(), null,
                    (execution, timeout) -> {
                        jdbc.update("INSERT INTO tool_effects(call_id) VALUES (?)", execution.protocolToolCallId());
                        return new ToolExecutionResult(true, execution.argumentsJson(), null, Map.of(), false);
                    });
        }
    }
}
