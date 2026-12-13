package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.memory.model.MemoryModels;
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

class BuiltinToolExecutorExtendedTest {

    @Test
    void execute_handlesContextValidationUnknownToolAndMemoryErrors() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_ext_mem",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "u1", "ses_u1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "u1", null, now);

                    BuiltinToolExecutor executor = env.builtinToolExecutor();
                    BuiltinExecutionContext ctx =
                            new BuiltinExecutionContext(
                                    "u1", "sess_1", null, List.of(), null, RetrievalOptions.DEFAULT);

                    assertThat(executor.execute("memory_save", null, Map.of()).errorCode())
                            .isEqualTo("tool_context_invalid");
                    assertThat(executor.execute("unknown_tool", ctx, Map.of()).errorCode())
                            .isEqualTo("tool_unavailable");
                    assertThat(executor.execute("memory_save", ctx, Map.of("content", 123)).errorCode())
                            .isEqualTo("user_memory_content_invalid");
                    assertThat(executor.execute("memory_save", ctx, Map.of("content", "   ")).errorCode())
                            .isEqualTo("user_memory_content_invalid");

                    // 成功保存一条真实记忆
                    ToolExecutionResult saved =
                            executor.execute("memory_save", ctx, Map.of("content", "ok"));
                    assertThat(saved.success()).isTrue();

                    // 关闭记忆开关 -> user_memory_disabled
                    env.jdbc()
                            .update(
                                    "INSERT INTO user_work_profiles (user_id, memory_enabled,"
                                            + " updated_at) VALUES (?, false, ?)"
                                            + " ON CONFLICT (user_id) DO UPDATE"
                                            + " SET memory_enabled = false",
                                    "u1",
                                    Timestamp.from(now));
                    assertThat(executor.execute("memory_save", ctx, Map.of("content", "m1")).errorCode())
                            .isEqualTo("user_memory_disabled");

                    // 恢复记忆开关并填满 500 条配额 -> user_memory_limit_reached
                    env.jdbc()
                            .update(
                                    "UPDATE user_work_profiles SET memory_enabled = true"
                                            + " WHERE user_id = ?",
                                    "u1");
                    Timestamp ts = Timestamp.from(now);
                    for (int i = 1; i < MemoryModels.MAX_MEMORIES_PER_USER; i++) {
                        env.jdbc()
                                .update(
                                        "INSERT INTO user_memories (id, user_id, scope, category,"
                                                + " pinned, content, source, created_at, updated_at)"
                                                + " VALUES (?, ?, 'personal', 'fact', false, ?,"
                                                + " 'manual', ?, ?)",
                                        "umem_fill_" + i,
                                        "u1",
                                        "quota item " + i,
                                        ts,
                                        ts);
                    }
                    assertThat(executor.execute("memory_save", ctx, Map.of("content", "m2")).errorCode())
                            .isEqualTo("user_memory_limit_reached");
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void executeListAndReadSessionFiles_coversAllBranchesAndErrorMessages() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_ext_file",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "u1", "ses_u1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "u1", null, now);

                    BuiltinToolExecutor executor = env.builtinToolExecutor();
                    BuiltinExecutionContext ctx =
                            new BuiltinExecutionContext(
                                    "u1", "sess_1", null, List.of(), null, RetrievalOptions.DEFAULT);
                    BuiltinExecutionContext noSession =
                            new BuiltinExecutionContext(
                                    "u1", " ", null, List.of(), null, RetrievalOptions.DEFAULT);

                    assertThat(executor.execute("list_session_files", noSession, Map.of()).errorCode())
                            .isEqualTo("session_file_unavailable");
                    assertThat(executor.execute("read_session_file", noSession, Map.of()).errorCode())
                            .isEqualTo("session_file_unavailable");

                    assertThat(
                                    executor.execute(
                                                    "list_session_files",
                                                    ctx,
                                                    Map.of("after_file_id", 123))
                                            .errorCode())
                            .isEqualTo("session_file_cursor_invalid");
                    assertThat(
                                    executor.execute(
                                                    "list_session_files", ctx, Map.of("limit", 1.5))
                                            .errorCode())
                            .isEqualTo("session_file_cursor_invalid");
                    assertThat(
                                    executor.execute(
                                                    "list_session_files", ctx, Map.of("limit", 999))
                                            .errorCode())
                            .isEqualTo("session_file_cursor_invalid");

                    MockMultipartFile textFile =
                            new MockMultipartFile(
                                    "file",
                                    "a.txt",
                                    "text/plain",
                                    "hello".getBytes(StandardCharsets.UTF_8));
                    SessionFileResponse uploadedText =
                            env.sessionFileService().upload("sess_1", "u1", "idem_text_1", textFile);

                    MockMultipartFile binFile =
                            new MockMultipartFile(
                                    "file",
                                    "img.png",
                                    "image/png",
                                    new byte[] {
                                        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
                                    });
                    SessionFileResponse uploadedBin =
                            env.sessionFileService().upload("sess_1", "u1", "idem_bin_1", binFile);

                    assertThat(executor.execute("list_session_files", ctx, Map.of()).success())
                            .isTrue();

                    assertThat(executor.execute("read_session_file", ctx, Map.of()).errorCode())
                            .isEqualTo("session_file_read_failed");
                    assertThat(
                                    executor.execute(
                                                    "read_session_file",
                                                    ctx,
                                                    Map.of("file_id", uploadedText.id(), "offset", -1))
                                            .errorCode())
                            .isEqualTo("session_file_read_failed");
                    assertThat(
                                    executor.execute(
                                                    "read_session_file",
                                                    ctx,
                                                    Map.of("file_id", uploadedText.id(), "offset", 1.5))
                                            .errorCode())
                            .isEqualTo("session_file_read_failed");

                    assertThat(
                                    executor.execute(
                                                    "read_session_file",
                                                    ctx,
                                                    Map.of("file_id", "missing_file"))
                                            .errorCode())
                            .isEqualTo("session_file_not_found");
                    assertThat(
                                    executor.execute(
                                                    "read_session_file",
                                                    ctx,
                                                    Map.of("file_id", uploadedBin.id()))
                                            .errorCode())
                            .isEqualTo("file_not_text");
                    assertThat(
                                    executor.execute(
                                                    "read_session_file",
                                                    ctx,
                                                    Map.of(
                                                            "file_id",
                                                            uploadedText.id(),
                                                            "offset",
                                                            99999))
                                            .errorCode())
                            .isEqualTo("file_offset_invalid");

                    ToolExecutionResult readOk =
                            executor.execute(
                                    "read_session_file",
                                    ctx,
                                    Map.of(
                                            "file_id", uploadedText.id(),
                                            "offset", 0,
                                            "limit_bytes", 1024));
                    assertThat(readOk.success()).isTrue();
                    assertThat((Map<String, Object>) readOk.outcome().get("data"))
                            .containsEntry("content", "hello");
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void historyRecallLimitsAlignAcrossToolPropertiesSchemaExecutorAndService() throws Exception {
        // 1. 下调上限（maxLimit=5 < 默认 10；maxLength=2000 < 默认 4000）
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_recall_low",
                props -> {
                    props.getTool().setHistorySearchMaxLimit(5);
                    props.getTool().setToolCallResultMaxLength(2000);
                },
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "u1", "ses_u1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "u1", "sess_1", "run_1", "tc_0", now);
                    String longText = "A".repeat(2500);
                    env.jdbc()
                            .update(
                                    "INSERT INTO execution_messages (id, session_id, run_id, thread_id,"
                                            + " sequence, role, parts, protocol_tool_call_id,"
                                            + " created_at, metadata)"
                                            + " VALUES ('emsg_res_0', 'sess_1', 'run_1', 'run_1', 2,"
                                            + " 'tool', ?::jsonb, 'proto_tc_0', ?, '{}'::jsonb)",
                                    "[{\"type\":\"text\",\"text\":\"" + longText + "\"}]",
                                    Timestamp.from(now));
                    env.jdbc()
                            .update(
                                    "UPDATE run_tool_calls SET status = 'completed',"
                                            + " result_message_id = 'emsg_res_0' WHERE id = 'tc_0'");
                    for (int i = 1; i < 8; i++) {
                        ToolIntegrationTestSupport.seedRunAndToolCall(
                                env.jdbc(), "u1", "sess_1", "run_1", "tc_" + i, now);
                    }

                    BuiltinCoreToolProvider provider =
                            new BuiltinCoreToolProvider(
                                    env.builtinToolExecutor(),
                                    env.sessionMapper(),
                                    env.argumentsValidator(),
                                    env.retryExecutor(),
                                    env.properties().getTool());
                    Map<String, Object> searchSchema =
                            extractFunctionParameters(provider, "search_session_history");
                    Map<String, Object> limitProp =
                            (Map<String, Object>)
                                    ((Map<String, Object>) searchSchema.get("properties"))
                                            .get("limit");
                    assertThat(limitProp.get("maximum")).isEqualTo(5);

                    BuiltinExecutionContext ctx =
                            new BuiltinExecutionContext(
                                    "u1", "sess_1", null, List.of(), null, RetrievalOptions.DEFAULT);
                    // 省略 limit 时应自动回落到有效默认值 5，而非 10
                    ToolExecutionResult defaultSearch =
                            env.builtinToolExecutor()
                                    .execute("search_session_history", ctx, Map.of());
                    assertThat(defaultSearch.success()).isTrue();
                    List<?> items =
                            (List<?>)
                                    ((Map<String, Object>) defaultSearch.outcome().get("data"))
                                            .get("items");
                    assertThat(items).hasSize(5);

                    // 省略 length 时应自动回落到有效默认值 2000，而非 4000
                    ToolExecutionResult defaultResult =
                            env.builtinToolExecutor()
                                    .execute(
                                            "get_tool_call_result",
                                            ctx,
                                            Map.of("tool_call_id", "tc_0"));
                    assertThat(defaultResult.success()).isTrue();
                    Map<String, Object> resultData =
                            (Map<String, Object>) defaultResult.outcome().get("data");
                    assertThat(resultData.get("length")).isEqualTo(2000);
                    assertThat(resultData.get("has_more")).isEqualTo(true);
                });

        // 2. 调高上限（maxLimit=25 > 20；maxLength=20000 > 16000）
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_builtin_recall_high",
                props -> {
                    props.getTool().setHistorySearchMaxLimit(25);
                    props.getTool().setToolCallResultMaxLength(20000);
                },
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "u1", "ses_u1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "u1", "sess_1", "run_1", "tc_0", now);
                    String longText = "B".repeat(18000);
                    env.jdbc()
                            .update(
                                    "INSERT INTO execution_messages (id, session_id, run_id, thread_id,"
                                            + " sequence, role, parts, protocol_tool_call_id,"
                                            + " created_at, metadata)"
                                            + " VALUES ('emsg_res_0', 'sess_1', 'run_1', 'run_1', 2,"
                                            + " 'tool', ?::jsonb, 'proto_tc_0', ?, '{}'::jsonb)",
                                    "[{\"type\":\"text\",\"text\":\"" + longText + "\"}]",
                                    Timestamp.from(now));
                    env.jdbc()
                            .update(
                                    "UPDATE run_tool_calls SET status = 'completed',"
                                            + " result_message_id = 'emsg_res_0' WHERE id = 'tc_0'");
                    for (int i = 1; i < 25; i++) {
                        ToolIntegrationTestSupport.seedRunAndToolCall(
                                env.jdbc(), "u1", "sess_1", "run_1", "tc_" + i, now);
                    }

                    BuiltinCoreToolProvider provider =
                            new BuiltinCoreToolProvider(
                                    env.builtinToolExecutor(),
                                    env.sessionMapper(),
                                    env.argumentsValidator(),
                                    env.retryExecutor(),
                                    env.properties().getTool());
                    Map<String, Object> searchSchema =
                            extractFunctionParameters(provider, "search_session_history");
                    Map<String, Object> limitProp =
                            (Map<String, Object>)
                                    ((Map<String, Object>) searchSchema.get("properties"))
                                            .get("limit");
                    assertThat(limitProp.get("maximum")).isEqualTo(25);

                    Map<String, Object> resultSchema =
                            extractFunctionParameters(provider, "get_tool_call_result");
                    Map<String, Object> lengthProp =
                            (Map<String, Object>)
                                    ((Map<String, Object>) resultSchema.get("properties"))
                                            .get("length");
                    assertThat(lengthProp.get("maximum")).isEqualTo(20000);

                    BuiltinExecutionContext ctx =
                            new BuiltinExecutionContext(
                                    "u1", "sess_1", null, List.of(), null, RetrievalOptions.DEFAULT);
                    ToolExecutionResult highSearch =
                            env.builtinToolExecutor()
                                    .execute(
                                            "search_session_history",
                                            ctx,
                                            Map.of("limit", 25));
                    assertThat(highSearch.success()).isTrue();
                    List<?> items =
                            (List<?>)
                                    ((Map<String, Object>) highSearch.outcome().get("data"))
                                            .get("items");
                    assertThat(items).hasSize(25);

                    ToolExecutionResult highResult =
                            env.builtinToolExecutor()
                                    .execute(
                                            "get_tool_call_result",
                                            ctx,
                                            Map.of("tool_call_id", "tc_0", "length", 18000));
                    assertThat(highResult.success()).isTrue();
                    Map<String, Object> resultData =
                            (Map<String, Object>) highResult.outcome().get("data");
                    assertThat(resultData.get("length")).isEqualTo(18000);
                    assertThat(resultData.get("has_more")).isEqualTo(false);
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractFunctionParameters(
            BuiltinCoreToolProvider provider, String functionName) {
        return provider.listTools(null, ToolOptions.DEFAULT).stream()
                .filter(d -> functionName.equals(d.functionName()))
                .map(d -> (Map<String, Object>) d.definition().get("function"))
                .map(f -> (Map<String, Object>) f.get("parameters"))
                .findFirst()
                .orElseThrow();
    }
}
