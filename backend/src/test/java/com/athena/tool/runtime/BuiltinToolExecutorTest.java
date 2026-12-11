package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryService;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.UserMemorySource;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinToolOutcome;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class BuiltinToolExecutorTest {

    private MemoryService memoryService;
    private SessionFileService sessionFileService;
    private BuiltinToolExecutor executor;
    private final Instant now = Instant.parse("2026-06-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        memoryService = mock(MemoryService.class);
        sessionFileService = mock(SessionFileService.class);
        executor =
                new BuiltinToolExecutor(
                        sessionFileService,
                        mock(BuiltinToolExecutor.KnowledgeSearchHook.class),
                        mock(SessionHistoryRecallService.class),
                        memoryService);
    }

    @Test
    void saveUserMemoryCallsMemoryServiceWithChatExplicitSourceAndMapsErrors() {
        BuiltinExecutionContext ctx = new BuiltinExecutionContext("usr_1", "sess_1");
        UserMemoryResponse savedResp =
                new UserMemoryResponse(
                        "mem_1",
                        "回复保持简洁",
                        UserMemorySource.CHAT_EXPLICIT,
                        now,
                        now);
        when(memoryService.saveMemory(
                        "usr_1",
                        "回复保持简洁",
                        "personal",
                        null,
                        "fact",
                        false,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1",
                        null))
                .thenReturn(new SaveMemoryOutcome(SaveMemoryStatus.CREATED, savedResp));

        BuiltinToolOutcome ok =
                executor.execute("save_user_memory", ctx, Map.of("content", "回复保持简洁"));
        assertEquals("ok", ok.status());
        assertEquals("user_memory_saved", ok.code());
        assertEquals("mem_1", ok.data().get("id"));
        assertEquals("chat_explicit", ok.data().get("source"));
        verify(memoryService)
                .saveMemory(
                        "usr_1",
                        "回复保持简洁",
                        "personal",
                        null,
                        "fact",
                        false,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1",
                        null);

        when(memoryService.saveMemory(
                        "usr_1",
                        "关闭测试",
                        "personal",
                        null,
                        "fact",
                        false,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1",
                        null))
                .thenThrow(new DomainException(HttpStatus.FORBIDDEN, "user_memory_disabled"));
        BuiltinToolOutcome disabled =
                executor.execute("save_user_memory", ctx, Map.of("content", "关闭测试"));
        assertEquals("error", disabled.status());
        assertEquals("user_memory_disabled", disabled.code());
    }

    @Test
    void sessionFileListAndReadDelegateToSessionFileService() {
        BuiltinExecutionContext ctx = new BuiltinExecutionContext("usr_1", "sess_1");
        SessionFileResponse file =
                new SessionFileResponse(
                        "file_1",
                        "sess_1",
                        "user_upload",
                        "report.txt",
                        "季度报告",
                        "text/plain",
                        128L,
                        "succeeded",
                        128L,
                        null,
                        now);

        when(sessionFileService.list("sess_1", "usr_1", null, 50))
                .thenReturn(new SessionFileListResponse(List.of(file), null));
        BuiltinToolOutcome listed = executor.execute("list_session_files", ctx, Map.of());
        assertEquals("ok", listed.status());
        assertEquals("session_files_listed", listed.code());
        assertTrue(listed.data().get("items") instanceof List<?>);

        when(sessionFileService.readText("sess_1", "usr_1", "file_1", 0, 1024))
                .thenReturn(
                        new SessionFileContentResponse(
                                file, "raw_text", 0L, 128L, "第一季度营收增长 20%", true, false));
        BuiltinToolOutcome read =
                executor.execute(
                        "read_session_file",
                        ctx,
                        Map.of("file_id", "file_1", "offset", 0, "limit_bytes", 1024));
        assertEquals("ok", read.status());
        assertEquals("session_file_read", read.code());
        assertEquals("第一季度营收增长 20%", read.data().get("content"));
        assertEquals(true, read.data().get("eof"));
    }

    @Test
    void knowledgeSearchHookIsExtensibleForMilestone4() {
        BuiltinExecutionContext ctx = new BuiltinExecutionContext("usr_1", "sess_1");
        BuiltinToolExecutor withHook =
                new BuiltinToolExecutor(
                        sessionFileService,
                        (c, args) ->
                                BuiltinToolOutcome.ok(
                                        "knowledge_searched",
                                        "检索完成",
                                        Map.of("query", args.get("query"))),
                        mock(SessionHistoryRecallService.class),
                        memoryService);
        BuiltinToolOutcome ok =
                withHook.execute("knowledge_search", ctx, Map.of("query", "差旅标准"));
        assertEquals("ok", ok.status());
        assertEquals("knowledge_searched", ok.code());
    }

    @Test
    void rejectsNonStringAfterFileIdCursor() {
        BuiltinExecutionContext ctx = new BuiltinExecutionContext("usr_1", "sess_1");
        BuiltinToolOutcome outcome =
                executor.execute("list_session_files", ctx, Map.of("after_file_id", 123));
        assertEquals("error", outcome.status());
        assertEquals("session_file_cursor_invalid", outcome.code());
        verifyNoInteractions(sessionFileService);
    }

    @Test
    void dispatchesSessionHistoryRecallToolsAndValidatesArguments() {
        SessionHistoryRecallService recallService = mock(SessionHistoryRecallService.class);
        BuiltinToolExecutor withRecall =
                new BuiltinToolExecutor(
                        sessionFileService,
                        mock(BuiltinToolExecutor.KnowledgeSearchHook.class),
                        recallService,
                        memoryService);
        BuiltinExecutionContext ctx = new BuiltinExecutionContext("usr_1", "sess_1");

        when(recallService.search("sess_1", "usr_1", "BATCH-01", "tool_calls", 5))
                .thenReturn(Map.of("items", List.of(), "total_matched", 0, "truncated", false));
        BuiltinToolOutcome searchOk =
                withRecall.execute(
                        "search_session_history",
                        ctx,
                        Map.of("query", "BATCH-01", "scope", "tool_calls", "limit", 5));
        assertEquals("ok", searchOk.status());
        assertEquals("session_history_searched", searchOk.code());

        BuiltinToolOutcome invalidLimit =
                withRecall.execute("search_session_history", ctx, Map.of("limit", 99));
        assertEquals("error", invalidLimit.status());
        assertEquals("session_history_limit_invalid", invalidLimit.code());

        when(recallService.getToolCallResult("sess_1", "usr_1", "tc_1", "result", true, 0, 4000))
                .thenReturn(Map.of("tool_call_id", "tc_1", "part", "result", "result", "{\"ok\":true}"));
        BuiltinToolOutcome getOk =
                withRecall.execute(
                        "get_tool_call_result", ctx, Map.of("tool_call_id", "tc_1"));
        assertEquals("ok", getOk.status());
        assertEquals("tool_call_result_loaded", getOk.code());

        when(recallService.getToolCallResult(
                        "sess_1", "usr_1", "tc_1", "arguments", true, 8000, 4000))
                .thenReturn(Map.of("tool_call_id", "tc_1", "part", "arguments", "arguments", "tail"));
        BuiltinToolOutcome getArgsOk =
                withRecall.execute(
                        "get_tool_call_result",
                        ctx,
                        Map.of("tool_call_id", "tc_1", "part", "arguments", "offset", 8000));
        assertEquals("ok", getArgsOk.status());
        assertEquals("tool_call_result_loaded", getArgsOk.code());

        BuiltinToolOutcome invalidPart =
                withRecall.execute(
                        "get_tool_call_result",
                        ctx,
                        Map.of("tool_call_id", "tc_1", "part", 123));
        assertEquals("error", invalidPart.status());
        assertEquals("tool_call_part_invalid", invalidPart.code());

        BuiltinToolOutcome missingCallId =
                withRecall.execute("get_tool_call_result", ctx, Map.of());
        assertEquals("error", missingCallId.status());
        assertEquals("tool_call_id_invalid", missingCallId.code());
    }

    @Test
    void dispatchesMemoryToolsWithScopeIsolation() {
        BuiltinToolExecutor withMemory =
                new BuiltinToolExecutor(
                        sessionFileService,
                        mock(BuiltinToolExecutor.KnowledgeSearchHook.class),
                        mock(SessionHistoryRecallService.class),
                        memoryService);
        BuiltinExecutionContext noProjectCtx = new BuiltinExecutionContext("usr_1", "sess_1");

        BuiltinToolOutcome noProjErr =
                withMemory.execute(
                        "memory_save",
                        noProjectCtx,
                        Map.of("content", "项目事实", "scope", "project"));
        assertEquals("error", noProjErr.status());
        assertEquals("memory_project_unavailable", noProjErr.code());

        BuiltinExecutionContext projCtx =
                new BuiltinExecutionContext("usr_1", "sess_1", "proj_1", List.of());
        UserMemoryResponse savedResp =
                new UserMemoryResponse(
                        "umem_1",
                        "预算 50 万",
                        "project",
                        "proj_1",
                        "项目A",
                        "fact",
                        false,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1",
                        Instant.now(),
                        Instant.now());
        when(memoryService.saveMemory(
                        "usr_1",
                        "预算 50 万",
                        "project",
                        "proj_1",
                        "fact",
                        false,
                        UserMemorySource.CHAT_EXPLICIT,
                        "sess_1",
                        null))
                .thenReturn(new SaveMemoryOutcome(SaveMemoryStatus.CREATED, savedResp));
        BuiltinToolOutcome saveOk =
                withMemory.execute(
                        "memory_save",
                        projCtx,
                        Map.of("content", "预算 50 万", "scope", "project"));
        assertEquals("ok", saveOk.status());
        assertEquals("created", saveOk.data().get("save_status"));

        when(memoryService.searchMemories(
                        "usr_1", "proj_1", "预算", "all", null, null, 8, 4000L, true, null))
                .thenReturn(new SearchMemoriesOutcome(List.of(savedResp), false, null));
        BuiltinToolOutcome searchOk =
                withMemory.execute("memory_search", projCtx, Map.of("query", "预算"));
        assertEquals("ok", searchOk.status());
        assertEquals(1, searchOk.data().get("total"));

        when(memoryService.isMemoryEnabled("usr_1")).thenReturn(true);
        when(memoryService.updateMemoryInContext(
                        "usr_1", "proj_1", null, "umem_1", "预算 60 万", null, true))
                .thenReturn(savedResp);
        BuiltinToolOutcome updateOk =
                withMemory.execute(
                        "memory_update",
                        projCtx,
                        Map.of("memory_id", "umem_1", "content", "预算 60 万", "pinned", true));
        assertEquals("ok", updateOk.status());

        BuiltinToolOutcome deleteOk =
                withMemory.execute(
                        "memory_delete",
                        projCtx,
                        Map.of("memory_id", "umem_1", "reason", "用户要求删除"));
        assertEquals("ok", deleteOk.status());
        assertEquals(true, deleteOk.data().get("deleted"));
        verify(memoryService).deleteMemoryInContext("usr_1", "proj_1", null, "umem_1");
    }
}
