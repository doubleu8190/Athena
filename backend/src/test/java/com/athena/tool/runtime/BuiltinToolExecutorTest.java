package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.security.enums.UserRole;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class BuiltinToolExecutorTest {

    private static BuiltinExecutionContext ctx(String ownerId, String sessionId) {
        return new BuiltinExecutionContext(
                ownerId, sessionId, null, List.of(), null, RetrievalOptions.DEFAULT);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(ToolExecutionResult result) {
        return (Map<String, Object>) result.outcome().get("data");
    }

    @Test
    void saveUserMemoryCallsMemoryServiceWithChatExplicitSourceAndMapsErrors() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_mem",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "usr_1", null, now);

                    BuiltinExecutionContext execCtx = ctx("usr_1", "sess_1");
                    ToolExecutionResult ok =
                            env.builtinToolExecutor()
                                    .execute("memory_save", execCtx, Map.of("content", "回复保持简洁"));
                    assertTrue(ok.success());
                    assertEquals("user_memory_saved", ok.outcome().get("code"));
                    assertNotNull(dataOf(ok).get("id"));
                    assertEquals("chat_explicit", dataOf(ok).get("source"));

                    // 关闭用户记忆开关 -> 真实 PostgreSQL 返回 user_memory_disabled
                    env.jdbc()
                            .update(
                                    "INSERT INTO user_work_profiles (user_id, memory_enabled,"
                                            + " updated_at) VALUES (?, false, ?)"
                                            + " ON CONFLICT (user_id) DO UPDATE"
                                            + " SET memory_enabled = false",
                                    "usr_1",
                                    Timestamp.from(now));
                    ToolExecutionResult disabled =
                            env.builtinToolExecutor()
                                    .execute("memory_save", execCtx, Map.of("content", "关闭测试"));
                    assertFalse(disabled.success());
                    assertEquals("user_memory_disabled", disabled.errorCode());
                });
    }

    @Test
    void sessionFileListAndReadDelegateToSessionFileService() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_file",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "usr_1", null, now);

                    MockMultipartFile upload =
                            new MockMultipartFile(
                                    "file",
                                    "report.txt",
                                    "text/plain",
                                    "第一季度营收增长 20%".getBytes(StandardCharsets.UTF_8));
                    SessionFileResponse uploaded =
                            env.sessionFileService().upload("sess_1", "usr_1", "idem_report_1", upload);

                    BuiltinExecutionContext execCtx = ctx("usr_1", "sess_1");
                    ToolExecutionResult listed =
                            env.builtinToolExecutor()
                                    .execute("list_session_files", execCtx, Map.of());
                    assertTrue(listed.success());
                    assertEquals("session_files_listed", listed.outcome().get("code"));
                    List<?> items = (List<?>) dataOf(listed).get("items");
                    assertEquals(1, items.size());

                    ToolExecutionResult read =
                            env.builtinToolExecutor()
                                    .execute(
                                            "read_session_file",
                                            execCtx,
                                            Map.of(
                                                    "file_id", uploaded.id(),
                                                    "offset", 0,
                                                    "limit_bytes", 1024));
                    assertTrue(read.success());
                    assertEquals("session_file_read", read.outcome().get("code"));
                    assertEquals("第一季度营收增长 20%", dataOf(read).get("content"));
                    assertEquals(true, dataOf(read).get("eof"));
                });
    }

    @Test
    void knowledgeSearchHookIsExtensibleForMilestone4() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_kb",
                null,
                env -> {
                    BuiltinExecutionContext execCtx = ctx("usr_1", "sess_1");
                    BuiltinToolExecutor withHook =
                            new BuiltinToolExecutor(
                                    env.sessionFileService(),
                                    (c, args) ->
                                            BuiltinToolExecutor.okResult(
                                                    "knowledge_searched",
                                                    "检索完成",
                                                    Map.of("query", args.get("query"))),
                                    env.historyRecallService(),
                                    env.memoryService(),
                                    env.toolProperties());
                    ToolExecutionResult ok =
                            withHook.execute("knowledge_search", execCtx, Map.of("query", "差旅标准"));
                    assertTrue(ok.success());
                    assertEquals("knowledge_searched", ok.outcome().get("code"));
                    assertEquals("差旅标准", dataOf(ok).get("query"));
                });
    }

    @Test
    void rejectsNonStringAfterFileIdCursor() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_cursor",
                null,
                env -> {
                    BuiltinExecutionContext execCtx = ctx("usr_1", "sess_1");
                    ToolExecutionResult outcome =
                            env.builtinToolExecutor()
                                    .execute(
                                            "list_session_files",
                                            execCtx,
                                            Map.of("after_file_id", 123));
                    assertFalse(outcome.success());
                    assertEquals("session_file_cursor_invalid", outcome.errorCode());
                });
    }

    @Test
    void dispatchesSessionHistoryRecallToolsAndValidatesArguments() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_recall",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "usr_1", "sess_1", "run_1", "tc_1", now);
                    String longArgs = "{\"batch\":\"BATCH-01\",\"padding\":\"" + "x".repeat(8050) + "\"}";
                    String callPartsJson =
                            "[{\"type\":\"tool_calls\",\"tool_calls\":[{\"id\":\"proto_tc_1\","
                                    + "\"type\":\"function\",\"function\":{\"name\":\"mcp__batch\","
                                    + "\"arguments\":"
                                    + com.athena.config.JacksonConfig.sharedJsonMapper()
                                            .writeValueAsString(longArgs)
                                    + "}}]}]";
                    String resultPartsJson =
                            "[{\"type\":\"text\",\"text\":\"{\\\"ok\\\":true,\\\"batch\\\":\\\"BATCH-01\\\"}\"}]";
                    env.jdbc()
                            .update(
                                    "UPDATE execution_messages SET parts = ?::jsonb WHERE id = 'emsg_run_1'",
                                    callPartsJson);
                    env.jdbc()
                            .update(
                                    "INSERT INTO execution_messages (id, session_id, run_id, thread_id,"
                                            + " sequence, role, parts, protocol_tool_call_id,"
                                            + " created_at, metadata)"
                                            + " VALUES ('emsg_res_1', 'sess_1', 'run_1', 'run_1', 2,"
                                            + " 'tool', ?::jsonb, 'proto_tc_1', ?, '{}'::jsonb)",
                                    resultPartsJson,
                                    Timestamp.from(now));
                    env.jdbc()
                            .update(
                                    "UPDATE run_tool_calls SET status = 'completed',"
                                            + " result_message_id = 'emsg_res_1' WHERE id = 'tc_1'");

                    BuiltinExecutionContext execCtx = ctx("usr_1", "sess_1");
                    ToolExecutionResult searchOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "search_session_history",
                                            execCtx,
                                            Map.of(
                                                    "query", "BATCH-01",
                                                    "scope", "tool_calls",
                                                    "limit", 5));
                    assertTrue(searchOk.success());
                    assertEquals("session_history_searched", searchOk.outcome().get("code"));
                    assertEquals(1, ((Number) dataOf(searchOk).get("total_matched")).intValue());

                    ToolExecutionResult invalidLimit =
                            env.builtinToolExecutor()
                                    .execute("search_session_history", execCtx, Map.of("limit", 99));
                    assertFalse(invalidLimit.success());
                    assertEquals("session_history_limit_invalid", invalidLimit.errorCode());

                    ToolExecutionResult getOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "get_tool_call_result",
                                            execCtx,
                                            Map.of("tool_call_id", "tc_1"));
                    assertTrue(getOk.success());
                    assertEquals("tool_call_result_loaded", getOk.outcome().get("code"));
                    assertEquals("{\"ok\":true,\"batch\":\"BATCH-01\"}", dataOf(getOk).get("result"));
                    assertTrue(dataOf(getOk).containsKey("arguments"));

                    ToolExecutionResult getPagedOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "get_tool_call_result",
                                            execCtx,
                                            Map.of("tool_call_id", "tc_1", "offset", 10));
                    assertTrue(getPagedOk.success());
                    assertFalse(dataOf(getPagedOk).containsKey("arguments"));

                    ToolExecutionResult getArgsOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "get_tool_call_result",
                                            execCtx,
                                            Map.of(
                                                    "tool_call_id", "tc_1",
                                                    "part", "arguments",
                                                    "offset", 8000));
                    assertTrue(getArgsOk.success());
                    assertEquals("tool_call_result_loaded", getArgsOk.outcome().get("code"));
                    assertTrue(String.valueOf(dataOf(getArgsOk).get("arguments")).endsWith("\"}"));

                    ToolExecutionResult invalidPart =
                            env.builtinToolExecutor()
                                    .execute(
                                            "get_tool_call_result",
                                            execCtx,
                                            Map.of("tool_call_id", "tc_1", "part", 123));
                    assertFalse(invalidPart.success());
                    assertEquals("tool_call_part_invalid", invalidPart.errorCode());

                    ToolExecutionResult missingCallId =
                            env.builtinToolExecutor()
                                    .execute("get_tool_call_result", execCtx, Map.of());
                    assertFalse(missingCallId.success());
                    assertEquals("tool_call_id_invalid", missingCallId.errorCode());
                });
    }

    @Test
    void dispatchesMemoryToolsWithScopeIsolation() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_scope",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedProject(
                            env.jdbc(), "proj_1", "usr_1", "项目A", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "usr_1", "proj_1", now);

                    BuiltinExecutionContext noProjectCtx = ctx("usr_1", "sess_1");
                    ToolExecutionResult noProjErr =
                            env.builtinToolExecutor()
                                    .execute(
                                            "memory_save",
                                            noProjectCtx,
                                            Map.of("content", "项目事实", "scope", "project"));
                    assertFalse(noProjErr.success());
                    assertEquals("memory_project_unavailable", noProjErr.errorCode());

                    BuiltinExecutionContext projCtx =
                            new BuiltinExecutionContext(
                                    "usr_1",
                                    "sess_1",
                                    "proj_1",
                                    List.of(),
                                    null,
                                    RetrievalOptions.DEFAULT);
                    ToolExecutionResult saveOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "memory_save",
                                            projCtx,
                                            Map.of("content", "预算 50 万", "scope", "project"));
                    assertTrue(saveOk.success());
                    assertEquals("created", dataOf(saveOk).get("save_status"));
                    String memoryId = (String) dataOf(saveOk).get("id");
                    assertNotNull(memoryId);

                    ToolExecutionResult searchOk =
                            env.builtinToolExecutor()
                                    .execute("memory_search", projCtx, Map.of("query", "预算"));
                    assertTrue(searchOk.success());
                    assertEquals(1, ((Number) dataOf(searchOk).get("total")).intValue());

                    ToolExecutionResult updateOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "memory_update",
                                            projCtx,
                                            Map.of(
                                                    "memory_id", memoryId,
                                                    "content", "预算 60 万",
                                                    "pinned", true));
                    assertTrue(updateOk.success());
                    assertEquals("预算 60 万", dataOf(updateOk).get("content"));

                    ToolExecutionResult deleteOk =
                            env.builtinToolExecutor()
                                    .execute(
                                            "memory_delete",
                                            projCtx,
                                            Map.of("memory_id", memoryId, "reason", "用户要求删除"));
                    assertTrue(deleteOk.success());
                    assertEquals(true, dataOf(deleteOk).get("deleted"));

                    // 删除后再次检索不再命中
                    ToolExecutionResult afterDelete =
                            env.builtinToolExecutor()
                                    .execute("memory_search", projCtx, Map.of("query", "预算"));
                    assertTrue(afterDelete.success());
                    assertEquals(0, ((Number) dataOf(afterDelete).get("total")).intValue());
                });
    }
}
