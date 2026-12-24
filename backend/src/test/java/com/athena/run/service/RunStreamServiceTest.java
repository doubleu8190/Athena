package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.security.enums.UserRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@link RunStreamService} SSE 流式订阅、批次处理与快照契约真实集成验证。
 */
class RunStreamServiceTest {

    @Test
    void terminalRunAppliesRetentionAndCompletesImmediately() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_term",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_sse_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    assertTrue(ctx.epochRegistry().register(runId, "worker_1", 1L));
                    ctx.jdbc().update("UPDATE runs SET status = 'completed' WHERE id = ?", runId);

                    SseEmitter emitter =
                            ctx.runStreamService().streamRun("ses_1", "usr_1", runId, null);
                    assertNotNull(emitter);

                    long deadline = System.currentTimeMillis() + 3_000L;
                    Long ttl = -1L;
                    while (System.currentTimeMillis() < deadline) {
                        ttl =
                                ctx.redis()
                                        .getExpire(
                                                RunStreamProtocol.streamKey(runId),
                                                TimeUnit.SECONDS);
                        if (ttl != null && ttl > 0L) {
                            break;
                        }
                        Thread.sleep(50L);
                    }
                    assertTrue(ttl != null && ttl > 0L);
                });
    }

    @Test
    void waitingForSubagentsSnapshotProjectsTasksAndApprovals() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_sub",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            0,
                            null,
                            null,
                            1L,
                            null,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_APPROVAL,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_1',"
                                            + " subagent_slug = 'researcher',"
                                            + " subagent_name = '调研助手' WHERE id = 'sub_1'");
                    RunEntity subEntity = ctx.runMapper().selectById("sub_1");
                    subEntity.setModelSnapshot(
                            new com.athena.llm.model.LlmModels.ModelSnapshot(
                                    "llmprof_seed",
                                    "llmprov_seed",
                                    "openai_compatible",
                                    com.athena.llm.enums.LlmProtocol.CHAT_COMPLETIONS,
                                    "Seed Model",
                                    "gpt-4o-mini",
                                    "General",
                                    true,
                                    1,
                                    128000,
                                    com.athena.llm.enums.TokenizerEncoding.O200K_BASE,
                                    true,
                                    true,
                                    false,
                                    4096,
                                    120,
                                    300,
                                    4,
                                    null));
                    subEntity.setToolSnapshot(new RunToolSnapshot(null, 1, "查询行业数据"));
                    ctx.snapshotService().saveSnapshot(subEntity);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_1", "ses_1", "sub_1", 1L, "assistant", "[]", now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtc_sub",
                            "sub_1",
                            "ses_1",
                            "call_sub_mcp",
                            1L,
                            0L,
                            "mcp_crm",
                            ToolKind.MCP.value(),
                            "crm__search",
                            RunToolCallStatus.PENDING_APPROVAL.value(),
                            "emsg_1",
                            null,
                            null,
                            null,
                            now);

                    RunEntity waitingParent =
                            ctx.runMapper().selectByIdSessionOwner("run_parent", "ses_1", "usr_1");
                    ObjectMapper snakeMapper = JacksonConfig.sharedSnakeCaseMapper();
                    String serialized =
                            snakeMapper.writeValueAsString(
                                    ctx.runStreamService()
                                            .buildSnapshotPayload(
                                                    waitingParent,
                                                    "ses_1",
                                                    "reset",
                                                    true,
                                                    null,
                                                    List.of(1),
                                                    "strminst_1"));
                    JsonNode root = snakeMapper.readTree(serialized);
                    assertEquals("waiting_for_subagents", root.get("status").asText());
                    assertEquals("reset", root.get("snapshot_mode").asText());
                    assertTrue(root.get("cache_complete").asBoolean());
                    assertEquals(1, root.get("saved_reasoning_rounds").get(0).asInt());
                    assertEquals("sub_1", root.get("subagent_tasks").get(0).get("sub_run_id").asText());
                    assertEquals(
                            "call_1",
                            root.get("subagent_tasks")
                                    .get(0)
                                    .get("parent_protocol_tool_call_id")
                                    .asText());
                    assertEquals(
                            "call_sub_mcp",
                            root.get("pending_subagent_approvals").get(0).get("call_id").asText());
                });
    }

    @Test
    void streamBatchEmitsDeltasWithVersionedCursorsAndReplaysPersistedEventsInDbOrder()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_xread",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);
                    ctx.jdbc().update("UPDATE runs SET event_sequence = 3 WHERE id = 'run_1'");
                    ctx.eventPublisher()
                            .publish("run_1", "ses_1", RunEventType.RUN_STARTED, Map.of("k", 1));

                    List<String> frames = new ArrayList<>();
                    SseEmitter emitter = capturingEmitter(frames);
                    RunStreamService.SseSession session =
                            new RunStreamService.SseSession(
                                    emitter, "run_1", "ses_1", "usr_1", 2L, 3L);
                    session.status = RunStatus.RUNNING;
                    session.streamInstanceId = "strminst_1";

                    String streamKey = RunStreamProtocol.streamKey("run_1");
                    MapRecord<String, Object, Object> textRec =
                            StreamRecords.mapBacked(
                                            Map.<Object, Object>of(
                                                    "kind", "text_delta",
                                                    "execution_epoch", "2",
                                                    "round_no", "1",
                                                    "delta_sequence", "1",
                                                    "text", "你好"))
                                    .withStreamKey(streamKey)
                                    .withId(RecordId.of("100-0"));
                    MapRecord<String, Object, Object> staleRec =
                            StreamRecords.mapBacked(
                                            Map.<Object, Object>of(
                                                    "kind", "text_delta",
                                                    "execution_epoch", "1",
                                                    "round_no", "1",
                                                    "delta_sequence", "1",
                                                    "text", "旧代次"))
                                    .withStreamKey(streamKey)
                                    .withId(RecordId.of("101-0"));
                    MapRecord<String, Object, Object> eventRec =
                            StreamRecords.mapBacked(
                                            Map.<Object, Object>of(
                                                    "kind", "run_event",
                                                    "sequence", "4"))
                                    .withStreamKey(streamKey)
                                    .withId(RecordId.of("102-0"));

                    RunStreamService.BatchResult result =
                            ctx.runStreamService()
                                    .processStreamBatch(
                                            session, List.of(textRec, staleRec, eventRec));
                    assertFalse(result.needRebootstrap());
                    assertFalse(result.hasMore());
                    assertEquals(2, frames.size());
                    assertEquals(4L, session.cursor);
                    assertEquals("102-0", session.lastRedisId);
                    assertTrue(frames.get(0).contains("v1:strminst_1:100-0"));
                    assertTrue(frames.get(0).contains("\"delta_sequence\":1"));
                    assertTrue(frames.get(1).contains("event:run_event"));
                    assertTrue(frames.get(1).contains("\"sequence\":4"));
                });
    }

    @Test
    void tryResumeFromCursorSendsReconcileSnapshotWithMissedEventsAndSavedRounds()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_resume",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_res_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    assertTrue(ctx.epochRegistry().register(runId, "worker_1", 1L));
                    String instanceId =
                            String.valueOf(
                                    ctx.redis()
                                            .opsForHash()
                                            .get(
                                                    RunStreamProtocol.metaKey(runId),
                                                    RunStreamProtocol.FIELD_STREAM_INSTANCE_ID));
                    String epochStartId =
                            String.valueOf(
                                    ctx.redis()
                                            .opsForHash()
                                            .get(
                                                    RunStreamProtocol.metaKey(runId),
                                                    RunStreamProtocol.FIELD_EPOCH_START_ID));

                    ctx.eventPublisher()
                            .publish(
                                    runId,
                                    "ses_1",
                                    RunEventType.TOOL_CALL_FINISHED,
                                    Map.of("tool", "search"));
                    ctx.reasoningService().saveRound(runId, "worker_1", 1L, 1, "思路1");

                    List<String> frames = new ArrayList<>();
                    SseEmitter emitter = capturingEmitter(frames);
                    RunStreamService.SseSession session =
                            new RunStreamService.SseSession(
                                    emitter, runId, "ses_1", "usr_1", 0L, 0L);

                    String cursor = "v1:" + instanceId + ":" + epochStartId;
                    boolean resumed = ctx.runStreamService().tryResumeFromCursor(session, cursor);
                    assertTrue(resumed);
                    assertEquals(epochStartId, session.lastRedisId);
                    assertEquals(2L, session.cursor);
                    assertEquals(2L, session.lastSnapshotEventSeq);
                    assertEquals(2, frames.size());
                    assertTrue(frames.get(0).contains("event:stream_resumed"));
                    assertTrue(frames.get(1).contains("event:snapshot"));
                    assertTrue(frames.get(1).contains("\"snapshot_mode\":\"reconcile\""));
                    assertTrue(frames.get(1).contains("\"saved_reasoning_rounds\":[1]"));
                    assertTrue(frames.get(1).contains("\"sequence\":1"));
                    assertTrue(frames.get(1).contains("\"sequence\":2"));
                });
    }

    @Test
    void streamBatchSkipsDuplicateRunEventReplayWhenCursorAlreadyAdvanced() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_dedup",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);
                    ctx.jdbc().update("UPDATE runs SET event_sequence = 3 WHERE id = 'run_1'");
                    ctx.eventPublisher().publish("run_1", "ses_1", RunEventType.RUN_STARTED, Map.of());
                    ctx.eventPublisher().publish("run_1", "ses_1", RunEventType.RUN_STARTED, Map.of());

                    List<String> frames = new ArrayList<>();
                    SseEmitter emitter = capturingEmitter(frames);
                    RunStreamService.SseSession session =
                            new RunStreamService.SseSession(
                                    emitter, "run_1", "ses_1", "usr_1", 2L, 3L);
                    session.status = RunStatus.RUNNING;
                    session.streamInstanceId = "strminst_1";

                    String streamKey = RunStreamProtocol.streamKey("run_1");
                    MapRecord<String, Object, Object> eventRec4 =
                            StreamRecords.mapBacked(
                                            Map.<Object, Object>of(
                                                    "kind", "run_event",
                                                    "sequence", "4"))
                                    .withStreamKey(streamKey)
                                    .withId(RecordId.of("100-0"));
                    MapRecord<String, Object, Object> eventRec5 =
                            StreamRecords.mapBacked(
                                            Map.<Object, Object>of(
                                                    "kind", "run_event",
                                                    "sequence", "5"))
                                    .withStreamKey(streamKey)
                                    .withId(RecordId.of("101-0"));

                    RunStreamService.BatchResult result =
                            ctx.runStreamService()
                                    .processStreamBatch(session, List.of(eventRec4, eventRec5));
                    assertFalse(result.needRebootstrap());
                    assertFalse(result.hasMore());
                    assertEquals(2, frames.size());
                    assertEquals(5L, session.cursor);
                });
    }

    @Test
    void buildReconcileSnapshotPayloadOmitsMessagesAndEvents() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_rec",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_rec",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET event_sequence = 7 WHERE id = 'run_rec'");

                    RunEntity running = ctx.runMapper().selectById("run_rec");
                    Map<String, Object> payload =
                            ctx.runStreamService()
                                    .buildReconcileSnapshotPayload(
                                            running, true, null, List.of(1, 2), "strminst_1");

                    assertEquals("reconcile", payload.get("snapshot_mode"));
                    assertEquals("running", payload.get("status"));
                    assertEquals(7L, payload.get("event_sequence"));
                    assertEquals(List.of(1, 2), payload.get("saved_reasoning_rounds"));
                    assertFalse(payload.containsKey("messages"));
                    assertFalse(payload.containsKey("events"));
                });
    }

    @Test
    void subagentSnapshotOmitsMainMessagesAndReturnsFinalOutputText() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_sub_snap",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            0,
                            null,
                            null,
                            1L,
                            null,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_done",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            now);
                    RunIntegrationTestSupport.seedConversationMessage(
                            ctx.jdbc(),
                            "msg_main_1",
                            "ses_1",
                            "user",
                            1L,
                            "[{\"type\":\"text\",\"text\":\"主会话消息不应泄露到子流快照\"}]",
                            "run_parent",
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sub_final",
                            "ses_1",
                            "sub_done",
                            1L,
                            "assistant",
                            "[{\"type\":\"text\",\"text\":\"子任务结论摘要\"}]",
                            now);

                    RunEntity subDone =
                            ctx.runMapper().selectByIdSessionOwner("sub_done", "ses_1", "usr_1");
                    Map<String, Object> payload =
                            ctx.runStreamService()
                                    .buildSnapshotPayload(
                                            subDone,
                                            "ses_1",
                                            "reset",
                                            true,
                                            null,
                                            List.of(1),
                                            "strminst_sub");

                    assertEquals("completed", payload.get("status"));
                    assertEquals(List.of(), payload.get("messages"));
                    assertEquals(Boolean.TRUE, payload.get("messages_complete"));
                    assertEquals(null, payload.get("assistant_message_id"));
                    assertEquals("子任务结论摘要", payload.get("final_output_text"));
                    assertFalse(payload.containsKey("subagent_tasks"));
                });
    }

    private static SseEmitter capturingEmitter(List<String> frames) {
        return new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                StringBuilder sb = new StringBuilder();
                for (var part : builder.build()) {
                    sb.append(part.getData());
                }
                frames.add(sb.toString());
            }
        };
    }
}
