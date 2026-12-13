package com.athena.tool.runtime;



import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.MemoryCategory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryService;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.enums.UserMemorySource;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.worker.RunExecutionOptions.RetrievalOptions;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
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

    private static BuiltinExecutionContext ctx(String ownerId, String sessionId) {
        return new BuiltinExecutionContext(
                ownerId, sessionId, null, List.of(), null, RetrievalOptions.DEFAULT);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(ToolExecutionResult result) {
        return (Map<String, Object>) result.outcome().get("data");
    }

    @Test
    void saveUserMemoryCallsMemoryServiceWithChatExplicitSourceAndMapsErrors() {
        BuiltinExecutionContext ctx = ctx("usr_1", "sess_1");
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

        ToolExecutionResult ok =
                executor.execute("memory_save", ctx, Map.of("content", "回复保持简洁"));
        assertTrue(ok.success());
        assertEquals("user_memory_saved", ok.outcome().get("code"));
        assertEquals("mem_1", dataOf(ok).get("id"));
        assertEquals("chat_explicit", dataOf(ok).get("source"));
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
        ToolExecutionResult disabled =
                executor.execute("memory_save", ctx, Map.of("content", "关闭测试"));
        assertFalse(disabled.success());
        assertEquals("user_memory_disabled", disabled.errorCode());
    }

    @Test
    void sessionFileListAndReadDelegateToSessionFileService() {
        BuiltinExecutionContext ctx = ctx("usr_1", "sess_1");
        SessionFileResponse file =
                new SessionFileResponse(
                        "file_1",
                        "sess_1",
                        SessionFileSource.UPLOAD,
                        "report.txt",
                        "季度报告",
                        "text/plain",
                        128L,
                        FileExtractionStatus.READY,
                        128L,
                        null,
                        now);

        when(sessionFileService.list("sess_1", "usr_1", null, 50))
                .thenReturn(new SessionFileListResponse(List.of(file), null));
        ToolExecutionResult listed = executor.execute("list_session_files", ctx, Map.of());
        assertTrue(listed.success());
        assertEquals("session_files_listed", listed.outcome().get("code"));
        assertTrue(dataOf(listed).get("items") instanceof List<?>);

        when(sessionFileService.readText("sess_1", "usr_1", "file_1", 0, 1024))
                .thenReturn(
                        new SessionFileContentResponse(
                                file, "raw_text", 0L, 128L, "第一季度营收增长 20%", true, false));
        ToolExecutionResult read =
                executor.execute(
                        "read_session_file",
                        ctx,
                        Map.of("file_id", "file_1", "offset", 0, "limit_bytes", 1024));
        assertTrue(read.success());
        assertEquals("session_file_read", read.outcome().get("code"));
        assertEquals("第一季度营收增长 20%", dataOf(read).get("content"));
        assertEquals(true, dataOf(read).get("eof"));
    }

    @Test
    void knowledgeSearchHookIsExtensibleForMilestone4() {
        BuiltinExecutionContext ctx = ctx("usr_1", "sess_1");
        BuiltinToolExecutor withHook =
                new BuiltinToolExecutor(
                        sessionFileService,
                        (c, args) ->
                                BuiltinToolExecutor.okResult(
                                        "knowledge_searched",
                                        "检索完成",
                                        Map.of("query", args.get("query"))),
                        mock(SessionHistoryRecallService.class),
                        memoryService);
        ToolExecutionResult ok =
                withHook.execute("knowledge_search", ctx, Map.of("query", "差旅标准"));
        assertTrue(ok.success());
        assertEquals("knowledge_searched", ok.outcome().get("code"));
    }

    @Test
    void rejectsNonStringAfterFileIdCursor() {
        BuiltinExecutionContext ctx = ctx("usr_1", "sess_1");
        ToolExecutionResult outcome =
                executor.execute("list_session_files", ctx, Map.of("after_file_id", 123));
        assertFalse(outcome.success());
        assertEquals("session_file_cursor_invalid", outcome.errorCode());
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
        BuiltinExecutionContext ctx = ctx("usr_1", "sess_1");

        when(recallService.search("sess_1", "usr_1", "BATCH-01", "tool_calls", 5))
                .thenReturn(Map.of("items", List.of(), "total_matched", 0, "truncated", false));
        ToolExecutionResult searchOk =
                withRecall.execute(
                        "search_session_history",
                        ctx,
                        Map.of("query", "BATCH-01", "scope", "tool_calls", "limit", 5));
        assertTrue(searchOk.success());
        assertEquals("session_history_searched", searchOk.outcome().get("code"));

        ToolExecutionResult invalidLimit =
                withRecall.execute("search_session_history", ctx, Map.of("limit", 99));
        assertFalse(invalidLimit.success());
        assertEquals("session_history_limit_invalid", invalidLimit.errorCode());

        when(recallService.getToolCallResult("sess_1", "usr_1", "tc_1", "result", true, 0, 4000))
                .thenReturn(Map.of("tool_call_id", "tc_1", "part", "result", "result", "{\"ok\":true}"));
        ToolExecutionResult getOk =
                withRecall.execute(
                        "get_tool_call_result", ctx, Map.of("tool_call_id", "tc_1"));
        assertTrue(getOk.success());
        assertEquals("tool_call_result_loaded", getOk.outcome().get("code"));

        when(recallService.getToolCallResult(
                        "sess_1", "usr_1", "tc_1", "arguments", true, 8000, 4000))
                .thenReturn(Map.of("tool_call_id", "tc_1", "part", "arguments", "arguments", "tail"));
        ToolExecutionResult getArgsOk =
                withRecall.execute(
                        "get_tool_call_result",
                        ctx,
                        Map.of("tool_call_id", "tc_1", "part", "arguments", "offset", 8000));
        assertTrue(getArgsOk.success());
        assertEquals("tool_call_result_loaded", getArgsOk.outcome().get("code"));

        ToolExecutionResult invalidPart =
                withRecall.execute(
                        "get_tool_call_result",
                        ctx,
                        Map.of("tool_call_id", "tc_1", "part", 123));
        assertFalse(invalidPart.success());
        assertEquals("tool_call_part_invalid", invalidPart.errorCode());

        ToolExecutionResult missingCallId =
                withRecall.execute("get_tool_call_result", ctx, Map.of());
        assertFalse(missingCallId.success());
        assertEquals("tool_call_id_invalid", missingCallId.errorCode());
    }

    @Test
    void dispatchesMemoryToolsWithScopeIsolation() {
        BuiltinToolExecutor withMemory =
                new BuiltinToolExecutor(
                        sessionFileService,
                        mock(BuiltinToolExecutor.KnowledgeSearchHook.class),
                        mock(SessionHistoryRecallService.class),
                        memoryService);
        BuiltinExecutionContext noProjectCtx = ctx("usr_1", "sess_1");

        ToolExecutionResult noProjErr =
                withMemory.execute(
                        "memory_save",
                        noProjectCtx,
                        Map.of("content", "项目事实", "scope", "project"));
        assertFalse(noProjErr.success());
        assertEquals("memory_project_unavailable", noProjErr.errorCode());

        BuiltinExecutionContext projCtx =
                new BuiltinExecutionContext(
                        "usr_1", "sess_1", "proj_1", List.of(), null, RetrievalOptions.DEFAULT);
        UserMemoryResponse savedResp =
                new UserMemoryResponse(
                        "umem_1",
                        "预算 50 万",
                        MemoryScope.PROJECT,
                        "proj_1",
                        "项目A",
                        MemoryCategory.FACT,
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
        ToolExecutionResult saveOk =
                withMemory.execute(
                        "memory_save",
                        projCtx,
                        Map.of("content", "预算 50 万", "scope", "project"));
        assertTrue(saveOk.success());
        assertEquals("created", dataOf(saveOk).get("save_status"));

        when(memoryService.searchMemories(
                        "usr_1", "proj_1", "预算", "all", null, null, 8, 4000L, true, null))
                .thenReturn(new SearchMemoriesOutcome(List.of(savedResp), false, null));
        ToolExecutionResult searchOk =
                withMemory.execute("memory_search", projCtx, Map.of("query", "预算"));
        assertTrue(searchOk.success());
        assertEquals(1, dataOf(searchOk).get("total"));

        when(memoryService.isMemoryEnabled("usr_1")).thenReturn(true);
        when(memoryService.updateMemoryInContext(
                        "usr_1", "proj_1", null, "umem_1", "预算 60 万", null, true))
                .thenReturn(savedResp);
        ToolExecutionResult updateOk =
                withMemory.execute(
                        "memory_update",
                        projCtx,
                        Map.of("memory_id", "umem_1", "content", "预算 60 万", "pinned", true));
        assertTrue(updateOk.success());

        ToolExecutionResult deleteOk =
                withMemory.execute(
                        "memory_delete",
                        projCtx,
                        Map.of("memory_id", "umem_1", "reason", "用户要求删除"));
        assertTrue(deleteOk.success());
        assertEquals(true, dataOf(deleteOk).get("deleted"));
        verify(memoryService).deleteMemoryInContext("usr_1", "proj_1", null, "umem_1");
    }
}
