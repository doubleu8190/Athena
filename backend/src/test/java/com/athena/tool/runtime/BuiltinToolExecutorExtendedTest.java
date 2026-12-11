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
import com.athena.preference.model.UserMemorySource;
import com.athena.preference.service.PreferenceService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinToolOutcome;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
        ctx = new BuiltinExecutionContext("u1", "sess_1");
    }

    @Test
    void execute_handlesContextValidationUnknownToolAndMemoryErrors() {
        assertThat(executor.execute("save_user_memory", null, Map.of()).code()).isEqualTo("tool_context_invalid");
        assertThat(executor.execute("unknown_tool", ctx, Map.of()).code()).isEqualTo("tool_unavailable");

        // Save user memory: invalid content, disabled, limit reached, content invalid, unexpected error, ok
        assertThat(executor.execute("save_user_memory", ctx, Map.of("content", 123)).code())
                .isEqualTo("user_memory_content_invalid");

        when(memoryService.saveMemory(
                        "u1", "m1", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled"));
        assertThat(executor.execute("save_user_memory", ctx, Map.of("content", "m1")).code())
                .isEqualTo("user_memory_disabled");

        when(memoryService.saveMemory(
                        "u1", "m2", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached"));
        assertThat(executor.execute("save_user_memory", ctx, Map.of("content", "m2")).code())
                .isEqualTo("user_memory_limit_reached");

        when(memoryService.saveMemory(
                        "u1", "m3", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_content_invalid"));
        assertThat(executor.execute("save_user_memory", ctx, Map.of("content", "m3")).code())
                .isEqualTo("user_memory_content_invalid");

        when(memoryService.saveMemory(
                        "u1", "m4", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenThrow(new RuntimeException("db down"));
        assertThat(executor.execute("save_user_memory", ctx, Map.of("content", "m4")).code())
                .isEqualTo("user_memory_unavailable");

        UserMemoryResponse savedResp = new UserMemoryResponse("um_1", "ok", UserMemorySource.CHAT_EXPLICIT, NOW, NOW);
        when(memoryService.saveMemory(
                        "u1", "ok", "personal", null, "fact", false, UserMemorySource.CHAT_EXPLICIT, "sess_1", null))
                .thenReturn(
                        new com.athena.memory.model.MemoryModels.SaveMemoryOutcome(
                                com.athena.memory.model.MemoryModels.SaveMemoryStatus.CREATED, savedResp));
        BuiltinToolOutcome saved = executor.execute("save_user_memory", ctx, Map.of("content", "ok"));
        assertThat(saved.status()).isEqualTo("ok");
    }

    @Test
    void executeListAndReadSessionFiles_coversAllBranchesAndErrorMessages() {
        BuiltinExecutionContext noSession = new BuiltinExecutionContext("u1", " ");
        assertThat(executor.execute("list_session_files", noSession, Map.of()).code()).isEqualTo("session_file_unavailable");
        assertThat(executor.execute("read_session_file", noSession, Map.of()).code()).isEqualTo("session_file_unavailable");

        assertThat(executor.execute("list_session_files", ctx, Map.of("after_file_id", 123)).code())
                .isEqualTo("session_file_cursor_invalid");
        assertThat(executor.execute("list_session_files", ctx, Map.of("limit", 1.5)).code())
                .isEqualTo("session_file_cursor_invalid");
        assertThat(executor.execute("list_session_files", ctx, Map.of("limit", 999)).code())
                .isEqualTo("session_file_cursor_invalid");

        SessionFileResponse fileDto = new SessionFileResponse(
                "f1", "sess_1", "upload", "a.txt", null, "text/plain", 10L, "none", null, null, NOW);
        when(sessionFileService.list("sess_1", "u1", null, 50))
                .thenReturn(new SessionFileListResponse(List.of(fileDto), null));
        assertThat(executor.execute("list_session_files", ctx, Map.of()).status()).isEqualTo("ok");

        // Read session file errors & success
        assertThat(executor.execute("read_session_file", ctx, Map.of()).code()).isEqualTo("session_file_read_failed");
        assertThat(executor.execute("read_session_file", ctx, Map.of("file_id", "f1", "offset", -1)).code())
                .isEqualTo("session_file_read_failed");
        assertThat(executor.execute("read_session_file", ctx, Map.of("file_id", "f1", "offset", 1.5)).code())
                .isEqualTo("session_file_read_failed");

        for (String errCode : List.of("session_file_not_found", "session_file_text_unavailable", "session_file_offset_invalid", "other_err")) {
            when(sessionFileService.readText(eq("sess_1"), eq("u1"), eq(errCode), eq(0L), any(Integer.class)))
                    .thenThrow(new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errCode));
            assertThat(executor.execute("read_session_file", ctx, Map.of("file_id", errCode)).code()).isEqualTo(errCode);
        }

        when(sessionFileService.readText("sess_1", "u1", "f1", 0L, 1024))
                .thenReturn(new SessionFileContentResponse(fileDto, "raw_text", 0, 5, "hello", true, false));
        BuiltinToolOutcome readOk = executor.execute("read_session_file", ctx, Map.of("file_id", "f1", "offset", 0, "limit_bytes", 1024));
        assertThat(readOk.status()).isEqualTo("ok");
        assertThat(readOk.data()).containsEntry("content", "hello");
    }
}
