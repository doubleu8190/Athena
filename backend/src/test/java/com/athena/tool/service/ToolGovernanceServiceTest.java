package com.athena.tool.service;




import com.athena.tool.enums.ToolSideEffectLevel;
import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.tool.model.ToolModels.PublicToolListResponse;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.athena.config.typehandler.JsonbStringMapTypeHandler;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PGobject;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class ToolGovernanceServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpServerMapper serverMapper;
    private McpToolMapper toolMapper;
    private AccessPolicyService accessPolicyService;
    private AuthSessionMapper authSessionMapper;
    private UserMapper userMapper;
    private TransactionTemplate transactionTemplate;
    private ToolGovernanceService service;
    private ToolApprovalFormatter formatter;
    private Instant now;

    @BeforeEach
    void setUp() {
        serverMapper = mock(McpServerMapper.class);
        toolMapper = mock(McpToolMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        userMapper = mock(UserMapper.class);
        transactionTemplate = mock(TransactionTemplate.class);
        now = Instant.parse("2026-06-01T00:00:00Z");

        when(transactionTemplate.execute(any()))
                .thenAnswer(
                        inv -> {
                            TransactionCallback<?> cb = inv.getArgument(0);
                            return cb.doInTransaction(mock(TransactionStatus.class));
                        });

        service =
                new ToolGovernanceService(
                        serverMapper,
                        toolMapper,
                        accessPolicyService,
                        authSessionMapper,
                        userMapper,
                        transactionTemplate,
                        Clock.fixed(now, ZoneOffset.UTC));
        formatter = new ToolApprovalFormatter();

        AuthSessionEntity activeSession = new AuthSessionEntity();
        activeSession.setId("ses_sa");
        activeSession.setUserId("usr_sa");
        activeSession.setExpiresAt(now.plusSeconds(3600));
        when(authSessionMapper.selectOne(any())).thenReturn(activeSession);

        UserEntity adminUser = new UserEntity();
        adminUser.setId("usr_sa");
        adminUser.setRole(UserRole.SUPER_ADMIN);
        adminUser.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectOne(any())).thenReturn(adminUser);
    }

    private AuthContext adminCtx() {
        return new AuthContext(
                new AuthUser(
                        "usr_sa",
                        "sa@corp.com",
                        "SuperAdmin",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_sa");
    }

    @Test
    void approvalFormatterRendersChineseCardAndWhitelistedResultsSafely() {
        Map<String, String> paramLabels = new LinkedHashMap<>();
        paramLabels.put("employee_name", "员工姓名");
        paramLabels.put("days", "请假天数");
        paramLabels.put("urgent", "是否加急");

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("employee_name", "张三\u0007");
        args.put("days", 3);
        args.put("urgent", true);
        args.put("internal_token", "secret-should-not-appear");

        ApprovalCardProjection card =
                formatter.formatApprovalCard(
                        "tool_1",
                        "mcp",
                        "mcp__1",
                        "发起请假审批",
                        "为 {employee_name} 发起 {days} 天请假申请（未知占位符 {missing}）",
                        paramLabels,
                        args);

        assertEquals("发起请假审批", card.displayName());
        assertEquals("为 张三 发起 3 天请假申请（未知占位符 {missing}）", card.approvalSummary());
        assertEquals(1, card.hiddenArgumentCount());
        assertEquals(
                List.of(
                        new FormattedToolArgument("employee_name", "员工姓名", "张三"),
                        new FormattedToolArgument("days", "请假天数", "3"),
                        new FormattedToolArgument("urgent", "是否加急", "是")),
                card.formattedArguments());
        assertFalse(
                card.formattedArguments().stream()
                        .anyMatch(item -> item.key().equals("internal_token")));

        // 结果白名单抽取
        Map<String, String> resultLabels = new LinkedHashMap<>();
        resultLabels.put("ticket_id", "工单编号");
        resultLabels.put("approved", "审批状态");
        List<FormattedToolArgument> results =
                formatter.projectWhitelistedResults(
                        Map.of(
                                "text",
                                "{\"ticket_id\":\"TK-99\",\"approved\":false,\"raw_secret\":\"leak\"}"),
                        resultLabels);
        assertEquals(
                List.of(
                        new FormattedToolArgument("ticket_id", "工单编号", "TK-99"),
                        new FormattedToolArgument("approved", "审批状态", "否")),
                results);
    }

    @Test
    void batchUpdateApprovalUpdatesAtomicallyAndRollsBackOnMissingTool() {
        McpToolEntity t1 = new McpToolEntity();
        t1.setId("tool_1");
        t1.setServerId("mcp_1");
        t1.setRemoteName("a");
        t1.setFunctionName("mcp__1");
        t1.setDescription("A");
        t1.setInputSchemaJson(Map.of("type", "object"));
        t1.setRequiresApproval(false);

        McpToolEntity t2 = new McpToolEntity();
        t2.setId("tool_2");
        t2.setServerId("mcp_1");
        t2.setRemoteName("b");
        t2.setFunctionName("mcp__2");
        t2.setDescription("B");
        t2.setInputSchemaJson(Map.of("type", "object"));
        t2.setRequiresApproval(false);

        when(toolMapper.selectActiveByIdsForUpdate(List.of("tool_2", "tool_1")))
                .thenReturn(List.of(t1, t2));

        List<AdminToolResponse> updated =
                service.batchUpdateToolApproval(
                        adminCtx(), new ToolBatchApprovalRequest(List.of("tool_2", "tool_1"), true));
        assertEquals(2, updated.size());
        assertEquals("tool_2", updated.get(0).toolId());
        assertEquals("tool_1", updated.get(1).toolId());
        assertTrue(updated.get(0).requiresApproval());
        assertTrue(updated.get(1).requiresApproval());
        verify(toolMapper).updateById(t1);
        verify(toolMapper).updateById(t2);

        // 缺失一个工具时抛出 404 mcp_tool_not_found
        when(toolMapper.selectActiveByIdsForUpdate(List.of("tool_1", "tool_missing")))
                .thenReturn(List.of(t1));
        DomainException notFound =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.batchUpdateToolApproval(
                                        adminCtx(),
                                        new ToolBatchApprovalRequest(
                                                List.of("tool_1", "tool_missing"), false)));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatus());
        assertEquals("mcp_tool_not_found", notFound.getCode());
    }

    @Test
    void updateToolMetadataSupportsPartialUpdateAndClearingDisplayName() throws Exception {
        McpToolEntity tool = new McpToolEntity();
        tool.setId("tool_1");
        tool.setServerId("mcp_1");
        tool.setRemoteName("r1");
        tool.setFunctionName("mcp__1");
        tool.setDescription("desc");
        tool.setInputSchemaJson(Map.of("type", "object"));
        tool.setRequiresApproval(false);
        tool.setDisplayName("旧名称");

        when(toolMapper.selectActiveByIdForUpdate("tool_1")).thenReturn(tool);
        ToolMetadataPatch patch =
                ToolMetadataPatch.fromJsonNode(
                        MAPPER.readTree(
                                """
                                {
                                  "requires_approval": true,
                                  "display_name": null,
                                  "parameter_labels": {"q": "关键词"}
                                }
                                """));
        AdminToolResponse resp = service.updateToolMetadata(adminCtx(), "tool_1", patch);
        assertTrue(resp.requiresApproval());
        assertNull(resp.displayName());
        assertEquals(Map.of("q", "关键词"), resp.parameterLabels());
    }

    @Test
    void listPublicToolsFiltersByAccessPolicyAndEnabledStatus() {
        McpServerEntity s1 = new McpServerEntity();
        s1.setId("mcp_1");
        s1.setVisibilityScope(VisibilityScope.COMPANY);
        s1.setEnabled(true);

        when(serverMapper.selectList(any())).thenReturn(List.of(s1));
        when(accessPolicyService.filterReadableTargets(
                        eq("usr_sa"), eq(ResourceType.MCP_SERVER), any()))
                .thenReturn(
                        List.of(
                                new ResourceAccessTarget(
                                        ResourceType.MCP_SERVER,
                                        "mcp_1",
                                        VisibilityScope.COMPANY,
                                        null,
                                        null)));
        when(toolMapper.selectCount(any())).thenReturn(1L);

        McpToolEntity t1 = new McpToolEntity();
        t1.setId("tool_1");
        t1.setServerId("mcp_1");
        t1.setDisplayName("公开工具");
        t1.setDescription("工具描述");
        when(toolMapper.selectList(any())).thenReturn(List.of(t1));

        PublicToolListResponse list = service.listPublicTools(adminCtx(), 1, 20);
        assertEquals(1L, list.total());
        assertEquals("tool_1", list.items().get(0).toolId());
        assertEquals("公开工具", list.items().get(0).displayName());
    }

    @Test
    void jsonbStringMapTypeHandlerRoundTripsAndMcpToolForUpdateQueriesBindEntityResultMap()
            throws Exception {
        JsonbStringMapTypeHandler handler = new JsonbStringMapTypeHandler();
        PreparedStatement ps = mock(PreparedStatement.class);
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("employee", "员工");
        labels.put("days", "天数");

        handler.setNonNullParameter(ps, 1, labels, JdbcType.OTHER);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(ps).setObject(eq(1), captor.capture());
        assertTrue(captor.getValue() instanceof PGobject);
        PGobject pgObject = (PGobject) captor.getValue();
        assertEquals("jsonb", pgObject.getType());

        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("parameter_labels_json")).thenReturn(pgObject.getValue());
        assertEquals(labels, handler.getNullableResult(rs, "parameter_labels_json"));

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(McpToolMapper.class);

        String expectedMapId =
                configuration
                        .getMappedStatement(McpToolMapper.class.getName() + ".selectById")
                        .getResultMaps()
                        .get(0)
                        .getId();
        for (String stmtName : List.of("selectActiveByIdForUpdate", "selectActiveByIdsForUpdate")) {
            MappedStatement ms =
                    configuration.getMappedStatement(McpToolMapper.class.getName() + "." + stmtName);
            assertFalse(ms.getResultMaps().isEmpty(), stmtName);
            ResultMap rm = ms.getResultMaps().get(0);
            assertEquals(expectedMapId, rm.getId(), stmtName);
            for (String prop : List.of("parameterLabelsJson", "resultLabelsJson")) {
                ResultMapping mapping =
                        rm.getResultMappings().stream()
                                .filter(m -> prop.equals(m.getProperty()))
                                .findFirst()
                                .orElseThrow();
                assertTrue(mapping.getTypeHandler() instanceof JsonbStringMapTypeHandler, prop);
            }
        }
    }

    @Test
    void updatesAndValidatesSideEffectLevelViaToolMetadataPatch() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        McpToolEntity locked = new McpToolEntity();
        locked.setId("tool_se");
        locked.setServerId("srv_1");
        locked.setRemoteName("crm_get");
        locked.setFunctionName("mcp__crm_get");
        locked.setSideEffectLevel(ToolSideEffectLevel.UNKNOWN);
        when(toolMapper.selectActiveByIdForUpdate("tool_se")).thenReturn(locked);

        ToolMetadataPatch patch = ToolMetadataPatch.fromJsonNode(
                mapper.readTree("{\"side_effect_level\":\"READ_ONLY\"}"));
        AdminToolResponse res = service.updateToolMetadata(adminCtx(), "tool_se", patch);
        assertEquals(ToolSideEffectLevel.READ_ONLY, res.sideEffectLevel());
        assertEquals(ToolSideEffectLevel.READ_ONLY, locked.getSideEffectLevel());

        ToolMetadataPatch lowercasePatch = ToolMetadataPatch.fromJsonNode(
                mapper.readTree("{\"side_effect_level\":\" read_only \"}"));
        AdminToolResponse lowerRes = service.updateToolMetadata(adminCtx(), "tool_se", lowercasePatch);
        assertEquals(ToolSideEffectLevel.READ_ONLY, lowerRes.sideEffectLevel());
        assertEquals("\"READ_ONLY\"", mapper.writeValueAsString(lowerRes.sideEffectLevel()));

        ToolMetadataPatch writePatch = ToolMetadataPatch.fromJsonNode(
                mapper.readTree("{\"side_effect_level\":\"write\"}"));
        AdminToolResponse writeRes = service.updateToolMetadata(adminCtx(), "tool_se", writePatch);
        assertEquals(ToolSideEffectLevel.WRITE, writeRes.sideEffectLevel());
        assertEquals("\"WRITE\"", mapper.writeValueAsString(writeRes.sideEffectLevel()));

        DomainException ex = assertThrows(
                DomainException.class,
                () -> ToolMetadataPatch.fromJsonNode(
                        mapper.readTree("{\"side_effect_level\":\"DANGEROUS\"}")));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("mcp_tool_metadata_invalid", ex.getCode());
    }
}
