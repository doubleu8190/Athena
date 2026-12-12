package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.enums.UserMemorySource;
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

class BuiltinToolExecutorExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private com.athena.memory.service.MemoryService memoryService;
    private SessionFileService sessionFileService;
    private BuiltinToolExecutor executor;
    private BuiltinExecutionContext ctx;

    @BeforeEach
    void setUp() {
        memoryService = mock(com.athena.memory.service.MemoryService.class);
        sessionFileService = mock(SessionFileService.class);
        executor =
                new BuiltinToolExecutor(
                        sessionFileService,
                        mock(BuiltinToolExecutor.KnowledgeSearchHook.class),
                        mock(com.athena.run.service.SessionHistoryRecallService.class),
                        memoryService);
        ctx = new BuiltinExecutionContext("u1", "sess_1", null, List.of(), null, RetrievalOptions.DEFAULT);
    }

    @Test
    void execute_handlesContextValidationUnknownToolAndMemoryErrors() {
        assertThat(executor.execute("memory_save", null, Map.of()).errorCode()).isEqualTo("tool_context_invalid");
        assertThat(executor.execute("unknown_tool", ctx, Map.of()).errorCode()).isEqualTo("tool_unavailable");

        assertThat(executor.execute("memory_save", ctx, Map.of("content", 123)).errorCode())
                .isEqualTo("user_memory_content_invalid");

        when(memoryService.saveMemory(
                        "u1", "m1", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled"));
        assertThat(executor.execute("memory_save", ctx, Map.of("content", "m1")).errorCode())
                .isEqualTo("user_memory_disabled");

        when(memoryService.saveMemory(
                        "u1", "m2", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached"));
        assertThat(executor.execute("memory_save", ctx, Map.of("content", "m2")).errorCode())
                .isEqualTo("user_memory_limit_reached");

        when(memoryService.saveMemory(
                        "u1", "m3", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_content_invalid"));
        assertThat(executor.execute("memory_save", ctx, Map.of("content", "m3")).errorCode())
                .isEqualTo("user_memory_content_invalid");

        when(memoryService.saveMemory(
                        "u1", "m4", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new RuntimeException("db down"));
        assertThat(executor.execute("memory_save", ctx, Map.of("content", "m4")).errorCode())
                .isEqualTo("user_memory_unavailable");

        UserMemoryResponse savedResp = new UserMemoryResponse("um_1", "ok", UserMemorySource.CHAT_EXPLICIT, NOW, NOW);
        when(memoryService.saveMemory(
                        "u1", "ok", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenReturn(
                        new com.athena.memory.model.MemoryModels.SaveMemoryOutcome(
                                com.athena.memory.enums.SaveMemoryStatus.CREATED, savedResp));
        ToolExecutionResult saved = executor.execute("memory_save", ctx, Map.of("content", "ok"));
        assertThat(saved.success()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void executeListAndReadSessionFiles_coversAllBranchesAndErrorMessages() {
        BuiltinExecutionContext noSession =
                new BuiltinExecutionContext("u1", " ", null, List.of(), null, RetrievalOptions.DEFAULT);
        assertThat(executor.execute("list_session_files", noSession, Map.of()).errorCode())
                .isEqualTo("session_file_unavailable");
        assertThat(executor.execute("read_session_file", noSession, Map.of()).errorCode())
                .isEqualTo("session_file_unavailable");

        assertThat(executor.execute("list_session_files", ctx, Map.of("after_file_id", 123)).errorCode())
                .isEqualTo("session_file_cursor_invalid");
        assertThat(executor.execute("list_session_files", ctx, Map.of("limit", 1.5)).errorCode())
                .isEqualTo("session_file_cursor_invalid");
        assertThat(executor.execute("list_session_files", ctx, Map.of("limit", 999)).errorCode())
                .isEqualTo("session_file_cursor_invalid");

        SessionFileResponse fileDto = new SessionFileResponse(
                "f1", "sess_1", com.athena.file.enums.SessionFileSource.UPLOAD, "a.txt", null, "text/plain", 10L, com.athena.file.enums.FileExtractionStatus.NONE, null, null, NOW);
        when(sessionFileService.list("sess_1", "u1", null, 50))
                .thenReturn(new SessionFileListResponse(List.of(fileDto), null));
        assertThat(executor.execute("list_session_files", ctx, Map.of()).success()).isTrue();

        assertThat(executor.execute("read_session_file", ctx, Map.of()).errorCode())
                .isEqualTo("session_file_read_failed");
        assertThat(executor.execute("read_session_file", ctx, Map.of("file_id", "f1", "offset", -1)).errorCode())
                .isEqualTo("session_file_read_failed");
        assertThat(executor.execute("read_session_file", ctx, Map.of("file_id", "f1", "offset", 1.5)).errorCode())
                .isEqualTo("session_file_read_failed");

        for (String errCode : List.of("session_file_not_found", "session_file_text_unavailable", "session_file_offset_invalid", "other_err")) {
            when(sessionFileService.readText(eq("sess_1"), eq("u1"), eq(errCode), eq(0L), any(Integer.class)))
                    .thenThrow(new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errCode));
            assertThat(executor.execute("read_session_file", ctx, Map.of("file_id", errCode)).errorCode())
                    .isEqualTo(errCode);
        }

        when(sessionFileService.readText("sess_1", "u1", "f1", 0L, 1024))
                .thenReturn(new SessionFileContentResponse(fileDto, "raw_text", 0, 5, "hello", true, false));
        ToolExecutionResult readOk =
                executor.execute("read_session_file", ctx, Map.of("file_id", "f1", "offset", 0, "limit_bytes", 1024));
        assertThat(readOk.success()).isTrue();
        assertThat((Map<String, Object>) readOk.outcome().get("data")).containsEntry("content", "hello");
    }
}
