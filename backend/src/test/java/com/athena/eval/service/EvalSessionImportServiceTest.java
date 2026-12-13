package com.athena.eval.service;



import com.athena.message.enums.ToolResultStatus;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.model.EvalModels.SessionImportPreviewResponse;
import com.athena.eval.model.EvalModels.SessionImportRequest;
import com.athena.eval.model.EvalModels.SessionImportResponse;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart.TextPart;
import com.athena.message.model.MessagePart.ToolCallPart;
import com.athena.message.model.MessagePart.ToolResultPart;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class EvalSessionImportServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-11T05:00:00Z");

    private EvalDatasetService datasetService;
    private EvalCaseDraftMapper caseDraftMapper;
    private SessionMapper sessionMapper;
    private ConversationMessageMapper messageMapper;
    private RunToolCallMapper toolCallMapper;
    private EvalSessionImportService service;
    private AuthContext admin;

    @BeforeEach
    void setUp() {
        datasetService = mock(EvalDatasetService.class);
        caseDraftMapper = mock(EvalCaseDraftMapper.class);
        sessionMapper = mock(SessionMapper.class);
        messageMapper = mock(ConversationMessageMapper.class);
        toolCallMapper = mock(RunToolCallMapper.class);
        service =
                new EvalSessionImportService(
                        datasetService,
                        caseDraftMapper,
                        sessionMapper,
                        messageMapper,
                        toolCallMapper,
                        Clock.fixed(NOW, ZoneOffset.UTC));
        admin =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "Admin",
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                NOW,
                                NOW),
                        "sess_auth");
    }

    @Test
    void previewAndImportRedactsPiiAndSetsSourceSessionId() {
        SessionEntity session = new SessionEntity();
        session.setId("sess_prod_1");
        session.setOrigin(SessionOrigin.USER);
        session.setTitle("客户 13812345678 咨询退货");
        session.setProjectId("proj_support");
        when(sessionMapper.selectById("sess_prod_1")).thenReturn(session);

        ConversationMessageEntity userMsg = new ConversationMessageEntity();
        userMsg.setId("msg_1");
        userMsg.setSessionId("sess_prod_1");
        userMsg.setRole(ConversationMessageRole.USER);
        userMsg.setSequence(1L);
        userMsg.setParts(List.of(new TextPart("联系邮箱 test@example.com，查订单")));

        ConversationMessageEntity assistantMsg = new ConversationMessageEntity();
        assistantMsg.setId("msg_2");
        assistantMsg.setSessionId("sess_prod_1");
        assistantMsg.setRole(ConversationMessageRole.ASSISTANT);
        assistantMsg.setSequence(2L);
        assistantMsg.setParts(List.of(new TextPart("已为您查询订单状态。")));

        when(messageMapper.selectList(any())).thenReturn(List.of(userMsg, assistantMsg));

        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setId("tc_1");
        tc.setToolId("kb_search");
        tc.setFunctionName("knowledge_search");
        when(toolCallMapper.selectList(any())).thenReturn(List.of(tc));

        SessionImportPreviewResponse preview =
                service.previewSessionImport(admin, "sess_prod_1");
        assertEquals("sess_prod_1", preview.sessionId());
        assertTrue(preview.suggestedTitle().contains("[REDACTED_PHONE]"));
        assertFalse(preview.redactions().isEmpty());
        assertEquals(List.of("knowledge_search"), preview.observedTools());
        assertEquals(2, preview.suggestedGraders().size());

        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_1");
        when(datasetService.requireDataset("eds_1")).thenReturn(ds);
        when(caseDraftMapper.selectCount(any())).thenReturn(0L);

        SessionImportResponse imported =
                service.importSessionAsCase(
                        admin,
                        "eds_1",
                        new SessionImportRequest(
                                "sess_prod_1",
                                "prod_case_01",
                                null,
                                null,
                                EvalCaseSeverity.CRITICAL,
                                null,
                                null,
                                null,
                                null,
                                null,
                                true));

        ArgumentCaptor<EvalCaseDraftEntity> captor =
                ArgumentCaptor.forClass(EvalCaseDraftEntity.class);
        verify(caseDraftMapper).insert(captor.capture());
        EvalCaseDraftEntity saved = captor.getValue();
        assertEquals("sess_prod_1", saved.getSourceSessionId());
        assertEquals(EvalCaseSeverity.CRITICAL, saved.getSeverity());
        assertNotNull(imported.evalCase());
        verify(datasetService).markDatasetDirtyById("eds_1", NOW);
    }

    @Test
    void rejectsEvalOriginAndMissingAndEmptySessions() {
        when(sessionMapper.selectById("sess_missing")).thenReturn(null);
        DomainException notFound =
                assertThrows(
                        DomainException.class,
                        () -> service.previewSessionImport(admin, "sess_missing"));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatus());

        SessionEntity evalSess = new SessionEntity();
        evalSess.setId("sess_eval");
        evalSess.setOrigin(SessionOrigin.EVAL);
        when(sessionMapper.selectById("sess_eval")).thenReturn(evalSess);
        DomainException evalOrigin =
                assertThrows(
                        DomainException.class,
                        () -> service.previewSessionImport(admin, "sess_eval"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, evalOrigin.getStatus());
        assertEquals("eval_session_origin_invalid", evalOrigin.getCode());

        SessionEntity emptySess = new SessionEntity();
        emptySess.setId("sess_empty");
        emptySess.setOrigin(SessionOrigin.USER);
        when(sessionMapper.selectById("sess_empty")).thenReturn(emptySess);
        when(messageMapper.selectList(any())).thenReturn(List.of());
        when(toolCallMapper.selectList(any())).thenReturn(List.of());
        DomainException emptyEx =
                assertThrows(
                        DomainException.class,
                        () -> service.previewSessionImport(admin, "sess_empty"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, emptyEx.getStatus());
        assertEquals("eval_session_empty", emptyEx.getCode());
    }

    @Test
    void rejectsDuplicateCaseKeyOnImport() {
        SessionEntity session = new SessionEntity();
        session.setId("sess_prod_2");
        session.setOrigin(SessionOrigin.USER);
        when(sessionMapper.selectById("sess_prod_2")).thenReturn(session);

        ConversationMessageEntity userMsg = new ConversationMessageEntity();
        userMsg.setId("msg_1");
        userMsg.setRole(ConversationMessageRole.USER);
        userMsg.setParts(List.of(new TextPart("你好")));
        when(messageMapper.selectList(any())).thenReturn(List.of(userMsg));
        when(toolCallMapper.selectList(any())).thenReturn(List.of());
        when(caseDraftMapper.selectCount(any())).thenReturn(1L);

        DomainException conflict =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.importSessionAsCase(
                                        admin,
                                        "eds_1",
                                        new SessionImportRequest(
                                                "sess_prod_2",
                                                "dup_key",
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                true)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("eval_case_key_exists", conflict.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void extractsAndRedactsSuggestedMcpToolMocksFromSession() {
        SessionEntity session = new SessionEntity();
        session.setId("sess_mcp_1");
        session.setOrigin(SessionOrigin.USER);
        session.setTitle("工单查询");
        when(sessionMapper.selectById("sess_mcp_1")).thenReturn(session);

        ConversationMessageEntity userMsg = new ConversationMessageEntity();
        userMsg.setId("msg_u1");
        userMsg.setRole(ConversationMessageRole.USER);
        userMsg.setSequence(1L);
        userMsg.setParts(List.of(new TextPart("查询订单 ORD-100")));

        ConversationMessageEntity assistantMsg = new ConversationMessageEntity();
        assistantMsg.setId("msg_a1");
        assistantMsg.setRole(ConversationMessageRole.ASSISTANT);
        assistantMsg.setSequence(2L);
        assistantMsg.setParts(List.of(
                new ToolCallPart("tc_1", "mcp__crm_get_order", Map.of("phone", "13812345678")),
                new ToolResultPart("tc_1", ToolResultStatus.SUCCESS, "用户邮箱 foo@example.com 订单正常", List.of()),
                new TextPart("已查询完成")));

        when(messageMapper.selectList(any())).thenReturn(List.of(userMsg, assistantMsg));

        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setId("rtc_1");
        tc.setProtocolToolCallId("tc_1");
        tc.setToolKind(ToolKind.MCP);
        tc.setFunctionName("mcp__crm_get_order");
        tc.setStatus(RunToolCallStatus.COMPLETED);
        when(toolCallMapper.selectList(any())).thenReturn(List.of(tc));

        SessionImportPreviewResponse preview = service.previewSessionImport(admin, "sess_mcp_1");
        assertEquals(1, preview.suggestedToolMocks().size());
        Map<String, Object> mockRule = (Map<String, Object>) preview.suggestedToolMocks().get(0);
        assertEquals("mcp__crm_get_order", mockRule.get("tool_name"));
        Map<String, Object> match = (Map<String, Object>) mockRule.get("match");
        Map<String, Object> args = (Map<String, Object>) match.get("args");
        assertEquals("[REDACTED_PHONE]", args.get("phone"));
        Map<String, Object> response = (Map<String, Object>) mockRule.get("response");
        assertEquals("success", response.get("status"));
        assertTrue(String.valueOf(response.get("output")).contains("[REDACTED_EMAIL]"));
    }
}
