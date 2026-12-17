package com.athena.tool.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.typehandler.JsonbStringMapTypeHandler;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.ToolIntegrationTestSupport.PgToolGovernanceContext;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolBatchMainAgentBindingRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ToolGovernanceServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static McpServerEntity seedServer(
            PgToolGovernanceContext ctx,
            String id,
            String name,
            VisibilityScope scope,
            boolean enabled) {
        Instant now = ctx.clock().instant();
        McpServerEntity server = new McpServerEntity();
        server.setId(id);
        server.setName(name);
        server.setTransport(McpTransport.STREAMABLE_HTTP);
        server.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/" + id));
        server.setVisibilityScope(scope);
        server.setEnabled(enabled);
        server.setCreatedBy("usr_sa");
        server.setCreatedAt(now);
        server.setUpdatedAt(now);
        ctx.mcpServerMapper().insert(server);
        return server;
    }

    private static McpToolEntity seedTool(
            PgToolGovernanceContext ctx,
            String id,
            String serverId,
            String remoteName,
            String functionName,
            String displayName,
            String description,
            boolean requiresApproval) {
        Instant now = ctx.clock().instant();
        McpToolEntity tool = new McpToolEntity();
        tool.setId(id);
        tool.setServerId(serverId);
        tool.setRemoteName(remoteName);
        tool.setFunctionName(functionName);
        tool.setDisplayName(displayName);
        tool.setDescription(description);
        tool.setInputSchema(Map.of("type", "object"));
        tool.setOutputSchema(Map.of("type", "object"));
        tool.setRequiresApproval(requiresApproval);
        tool.setSideEffectLevel(ToolSideEffectLevel.UNKNOWN);
        tool.setCreatedAt(now);
        ctx.mcpToolMapper().insert(tool);
        return tool;
    }

    @Test
    void approvalFormatterRendersChineseCardAndWhitelistedResultsSafely() {
        ToolApprovalFormatter formatter = new ToolApprovalFormatter();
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
                        "为 [(${fmt(args['employee_name'])})] 发起 [(${fmt(args['days'])})] 天请假申请（原样文本 {missing}）",
                        paramLabels,
                        args);

        assertEquals("发起请假审批", card.displayName());
        assertEquals("为 张三 发起 3 天请假申请（原样文本 {missing}）", card.approvalSummary());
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
    void batchUpdateApprovalUpdatesAtomicallyAndRollsBackOnMissingTool() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_batch",
                ctx -> {
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "HR", VisibilityScope.COMPANY, true);
                    seedTool(ctx, "tool_1", "mcp_1", "a", "mcp__1", null, "A", false);
                    seedTool(ctx, "tool_2", "mcp_1", "b", "mcp__2", null, "B", false);

                    List<AdminToolResponse> updated =
                            ctx.toolGovernanceService()
                                    .batchUpdateToolApproval(
                                            admin,
                                            new ToolBatchApprovalRequest(
                                                    List.of("tool_2", "tool_1"), true));
                    assertEquals(2, updated.size());
                    assertEquals("tool_2", updated.get(0).toolId());
                    assertEquals("tool_1", updated.get(1).toolId());
                    assertTrue(updated.get(0).requiresApproval());
                    assertTrue(updated.get(1).requiresApproval());
                    assertTrue(ctx.mcpToolMapper().selectById("tool_1").getRequiresApproval());
                    assertTrue(ctx.mcpToolMapper().selectById("tool_2").getRequiresApproval());

                    DomainException notFound =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolApproval(
                                                            admin,
                                                            new ToolBatchApprovalRequest(
                                                                    List.of(
                                                                            "tool_1",
                                                                            "tool_missing"),
                                                                    false)));
                    assertEquals(HttpStatus.NOT_FOUND, notFound.getStatus());
                    assertEquals("mcp_tool_not_found", notFound.getCode());
                    // 原子回滚：tool_1 仍保持 true
                    assertTrue(ctx.mcpToolMapper().selectById("tool_1").getRequiresApproval());
                });
    }

    @Test
    void updateToolMetadataSupportsPartialUpdateAndClearingDisplayName() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_meta",
                ctx -> {
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "HR", VisibilityScope.COMPANY, true);
                    seedTool(ctx, "tool_1", "mcp_1", "r1", "mcp__1", "旧名称", "desc", false);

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
                    AdminToolResponse resp =
                            ctx.toolGovernanceService().updateToolMetadata(admin, "tool_1", patch);
                    assertTrue(resp.requiresApproval());
                    assertNull(resp.displayName());
                    assertEquals(Map.of("q", "关键词"), resp.parameterLabels());
                    assertEquals(Map.of("type", "object"), resp.outputSchema());

                    McpToolEntity persisted = ctx.mcpToolMapper().selectById("tool_1");
                    assertTrue(persisted.getRequiresApproval());
                    assertNull(persisted.getDisplayName());
                    assertEquals(Map.of("q", "关键词"), persisted.getParameterLabels());

                    // 验证 result_summary_template 保存、清空与语法校验
                    String validResultTpl = "单号：[(${fmt(result['order_no'])})]";
                    AdminToolResponse savedResultTpl =
                            ctx.toolGovernanceService()
                                    .updateToolMetadata(
                                            admin,
                                            "tool_1",
                                            ToolMetadataPatch.fromJsonNode(
                                                    MAPPER.valueToTree(
                                                            Map.of(
                                                                    "result_summary_template",
                                                                    validResultTpl))));
                    assertEquals(validResultTpl, savedResultTpl.resultSummaryTemplate());
                    assertEquals(
                            validResultTpl,
                            ctx.mcpToolMapper().selectById("tool_1").getResultSummaryTemplate());

                    AdminToolResponse clearedResultTpl =
                            ctx.toolGovernanceService()
                                    .updateToolMetadata(
                                            admin,
                                            "tool_1",
                                            ToolMetadataPatch.fromJsonNode(
                                                    MAPPER.valueToTree(
                                                            Map.of(
                                                                    "result_summary_template",
                                                                    "   "))));
                    assertNull(clearedResultTpl.resultSummaryTemplate());
                    assertNull(ctx.mcpToolMapper().selectById("tool_1").getResultSummaryTemplate());

                    DomainException invalidResultTpl =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .updateToolMetadata(
                                                            admin,
                                                            "tool_1",
                                                            ToolMetadataPatch.fromJsonNode(
                                                                    MAPPER.valueToTree(
                                                                            Map.of(
                                                                                    "result_summary_template",
                                                                                    "[(${fmt(args['order_no'])})]"
                                                                            )))));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, invalidResultTpl.getStatus());
                    assertEquals(
                            "mcp_tool_result_template_invalid", invalidResultTpl.getCode());
                });
    }

    @Test
    void updateToolMetadataValidatesThymeleafSummaryTemplateSyntax() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_template",
                ctx -> {
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "HR", VisibilityScope.COMPANY, true);
                    seedTool(ctx, "tool_1", "mcp_1", "r1", "mcp__1", "工具", "desc", false);

                    String validTemplate =
                            "向 [(${fmt(args['payee'])})] 发起 "
                                    + "[(${fmt(args['amount'])})] 元付款"
                                    + "[# th:if=\"${args['urgent'] == true}\"]（加急）[/]";
                    ToolMetadataPatch validPatch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.valueToTree(
                                            Map.of(
                                                    "approval_summary_template",
                                                    validTemplate)));
                    AdminToolResponse updated =
                            ctx.toolGovernanceService()
                                    .updateToolMetadata(admin, "tool_1", validPatch);
                    assertEquals(validTemplate, updated.approvalSummaryTemplate());

                    ToolMetadataPatch invalidPatch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.valueToTree(
                                            Map.of(
                                                    "approval_summary_template",
                                                    "[(${T(java.lang.Runtime).getRuntime().exec('id')})]")));
                    DomainException rejected =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .updateToolMetadata(
                                                            admin,
                                                            "tool_1",
                                                            invalidPatch));
                    assertEquals(
                            "mcp_tool_approval_template_invalid",
                            rejected.getCode());
                    assertEquals(
                            validTemplate,
                            ctx.mcpToolMapper()
                                    .selectById("tool_1")
                                    .getApprovalSummaryTemplate());
                });
    }

    @Test
    void migrationClearsOnlyExistingApprovalSummaryTemplates() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_template_migration",
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_sa",
                            "ses_sa",
                            UserRole.SUPER_ADMIN,
                            "SA001",
                            ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "HR", VisibilityScope.COMPANY, true);
                    McpToolEntity seeded =
                            seedTool(
                                    ctx,
                                    "tool_1",
                                    "mcp_1",
                                    "r1",
                                    "mcp__1",
                                    "保留名称",
                                    "保留描述",
                                    true);
                    seeded.setApprovalSummaryTemplate("旧模板 {employee}");
                    seeded.setDisplayName("保留名称");
                    seeded.setParameterLabels(Map.of("employee", "员工"));
                    seeded.setResultLabels(Map.of());
                    ctx.mcpToolMapper().updateById(seeded);

                    String migration;
                    try (InputStream stream =
                            getClass()
                                    .getResourceAsStream(
                                            "/db/migration/V3__clear_legacy_approval_summary_templates.sql")) {
                        assertNotNull(stream);
                        migration = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                    }
                    ctx.jdbc().execute(migration);

                    McpToolEntity migrated = ctx.mcpToolMapper().selectById("tool_1");
                    assertNull(migrated.getApprovalSummaryTemplate());
                    assertEquals("保留名称", migrated.getDisplayName());
                    assertEquals("保留描述", migrated.getDescription());
                    assertEquals(Map.of("employee", "员工"), migrated.getParameterLabels());
                    assertTrue(migrated.getRequiresApproval());
                });
    }

    @Test
    void listAdminToolsFiltersByServerIdAndMainAgentBindingAndSupportsBatchBinding()
            throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_binding",
                ctx -> {
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "服务1", VisibilityScope.COMPANY, true);
                    seedServer(ctx, "mcp_2", "服务2", VisibilityScope.COMPANY, false);
                    seedTool(ctx, "tool_1", "mcp_1", "r1", "mcp__1", "工具1", "描述1", false);
                    seedTool(ctx, "tool_2", "mcp_2", "r2", "mcp__2", "工具2", "描述2", false);

                    AdminToolListResponse byServer =
                            ctx.toolGovernanceService()
                                    .listAdminTools(admin, 1, 20, "mcp_1", null);
                    assertEquals(1L, byServer.total());
                    assertEquals("tool_1", byServer.items().get(0).toolId());
                    assertFalse(byServer.items().get(0).boundToMainAgent());

                    List<AdminToolResponse> bound =
                            ctx.toolGovernanceService()
                                    .batchUpdateToolMainAgentBinding(
                                            admin,
                                            new ToolBatchMainAgentBindingRequest(
                                                    List.of("tool_1"), true));
                    assertEquals(1, bound.size());
                    assertTrue(bound.get(0).boundToMainAgent());

                    AdminToolListResponse boundOnly =
                            ctx.toolGovernanceService()
                                    .listAdminTools(admin, 1, 20, null, true);
                    assertEquals(1L, boundOnly.total());
                    assertEquals("tool_1", boundOnly.items().get(0).toolId());

                    AdminToolListResponse tooLongServerId =
                            ctx.toolGovernanceService()
                                    .listAdminTools(admin, 1, 20, "a".repeat(65), null);
                    assertEquals(0L, tooLongServerId.total());
                    assertTrue(tooLongServerId.items().isEmpty());

                    AdminToolListResponse controlCharServerId =
                            ctx.toolGovernanceService()
                                    .listAdminTools(admin, 1, 20, "mcp_1\u0000", null);
                    assertEquals(0L, controlCharServerId.total());
                    assertTrue(controlCharServerId.items().isEmpty());

                    DomainException rollbackEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolMainAgentBinding(
                                                            admin,
                                                            new ToolBatchMainAgentBindingRequest(
                                                                    List.of("tool_2", "missing"),
                                                                    true)));
                    assertEquals("mcp_tool_not_found", rollbackEx.getCode());
                    assertFalse(
                            Boolean.TRUE.equals(
                                    ctx.mcpToolMapper().selectById("tool_2").getBoundToMainAgent()));
                });
    }

    @Test
    void batchUpdateMainAgentBindingAndSinglePatchEnforceAuthAndValidationBoundaries()
            throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_binding_boundary",
                ctx -> {
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    ctx.clock().instant());
                    AuthContext member =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_mem",
                                    "ses_mem",
                                    UserRole.MEMBER,
                                    "MEM001",
                                    ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "服务1", VisibilityScope.COMPANY, true);
                    seedTool(ctx, "tool_1", "mcp_1", "r1", "mcp__1", "工具1", "描述1", false);

                    // 1. 非超管调用批量主 Agent 绑定返回 403
                    DomainException forbidden =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolMainAgentBinding(
                                                            member,
                                                            new ToolBatchMainAgentBindingRequest(
                                                                    List.of("tool_1"), true)));
                    assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());
                    assertEquals("mcp_admin_required", forbidden.getCode());
                    assertFalse(
                            Boolean.TRUE.equals(
                                    ctx.mcpToolMapper().selectById("tool_1").getBoundToMainAgent()));

                    // 2. 批量绑定 boundToMainAgent 为 null 或非法参数返回 422
                    DomainException nullFlag =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolMainAgentBinding(
                                                            admin,
                                                            new ToolBatchMainAgentBindingRequest(
                                                                    List.of("tool_1"), null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, nullFlag.getStatus());
                    assertEquals("mcp_tool_policy_invalid", nullFlag.getCode());

                    DomainException nullRequest =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolMainAgentBinding(admin, null));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, nullRequest.getStatus());
                    assertEquals("mcp_tool_policy_invalid", nullRequest.getCode());

                    DomainException emptyIds =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolMainAgentBinding(
                                                            admin,
                                                            new ToolBatchMainAgentBindingRequest(
                                                                    List.of(), true)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, emptyIds.getStatus());
                    assertEquals("mcp_tool_policy_invalid", emptyIds.getCode());

                    DomainException duplicateIds =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolMainAgentBinding(
                                                            admin,
                                                            new ToolBatchMainAgentBindingRequest(
                                                                    List.of("tool_1", "tool_1"),
                                                                    true)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, duplicateIds.getStatus());
                    assertEquals("mcp_tool_policy_invalid", duplicateIds.getCode());

                    // 3. 单条 PATCH 传入 bound_to_main_agent: null 在 JSON 解析与服务校验两层均返回 422
                    DomainException jsonNullBinding =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ToolMetadataPatch.fromJsonNode(
                                                    MAPPER.readTree(
                                                            "{\"bound_to_main_agent\": null}")));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, jsonNullBinding.getStatus());
                    assertEquals("mcp_request_invalid", jsonNullBinding.getCode());

                    ToolMetadataPatch directNullBindingPatch =
                            new ToolMetadataPatch(
                                    false,
                                    null,
                                    true,
                                    null,
                                    false,
                                    null,
                                    false,
                                    null,
                                    false,
                                    null,
                                    false,
                                    null,
                                    false,
                                    null,
                                    false,
                                    null);
                    DomainException serviceNullBinding =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .updateToolMetadata(
                                                            admin,
                                                            "tool_1",
                                                            directNullBindingPatch));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, serviceNullBinding.getStatus());
                    assertEquals("mcp_tool_policy_invalid", serviceNullBinding.getCode());
                    assertFalse(
                            Boolean.TRUE.equals(
                                    ctx.mcpToolMapper().selectById("tool_1").getBoundToMainAgent()));
                });
    }

    @Test
    void jsonbStringMapTypeHandlerRoundTripsAndMcpToolForUpdateQueriesBindEntityResultMap()
            throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_jsonb",
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_sa",
                            "ses_sa",
                            UserRole.SUPER_ADMIN,
                            "SA001",
                            ctx.clock().instant());
                    seedServer(ctx, "mcp_1", "HR", VisibilityScope.COMPANY, true);

                    Map<String, String> paramLabels = new LinkedHashMap<>();
                    paramLabels.put("employee", "员工");
                    paramLabels.put("days", "天数");
                    Map<String, String> resultLabels = new LinkedHashMap<>();
                    resultLabels.put("ticket_id", "工单号");

                    McpToolEntity entity =
                            seedTool(ctx, "tool_jsonb", "mcp_1", "r1", "mcp__j1", "标签测试", "d", false);
                    entity.setParameterLabels(paramLabels);
                    entity.setResultLabels(resultLabels);
                    ctx.mcpToolMapper().updateById(entity);

                    ctx.transactionTemplate()
                            .executeWithoutResult(
                                    status -> {
                                        McpToolEntity locked =
                                                ctx.mcpToolMapper()
                                                        .selectActiveByIdForUpdate("tool_jsonb");
                                        assertEquals(paramLabels, locked.getParameterLabels());
                                        assertEquals(resultLabels, locked.getResultLabels());

                                        List<McpToolEntity> lockedList =
                                                ctx.mcpToolMapper()
                                                        .selectActiveByIdsForUpdate(
                                                                List.of("tool_jsonb"));
                                        assertEquals(1, lockedList.size());
                                        assertEquals(
                                                paramLabels, lockedList.get(0).getParameterLabels());
                                        assertEquals(
                                                resultLabels, lockedList.get(0).getResultLabels());
                                    });
                });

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
            for (String prop : List.of("parameterLabels", "resultLabels")) {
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
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_side_effect",
                ctx -> {
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    ctx.clock().instant());
                    seedServer(ctx, "srv_1", "CRM", VisibilityScope.COMPANY, true);
                    seedTool(ctx, "tool_se", "srv_1", "crm_get", "mcp__crm_get", null, "CRM", false);

                    ToolMetadataPatch patch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.readTree("{\"side_effect_level\":\"READ_ONLY\"}"));
                    AdminToolResponse res =
                            ctx.toolGovernanceService().updateToolMetadata(admin, "tool_se", patch);
                    assertEquals(ToolSideEffectLevel.READ_ONLY, res.sideEffectLevel());
                    assertEquals(
                            ToolSideEffectLevel.READ_ONLY,
                            ctx.mcpToolMapper().selectById("tool_se").getSideEffectLevel());

                    ToolMetadataPatch lowercasePatch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.readTree("{\"side_effect_level\":\" read_only \"}"));
                    AdminToolResponse lowerRes =
                            ctx.toolGovernanceService()
                                    .updateToolMetadata(admin, "tool_se", lowercasePatch);
                    assertEquals(ToolSideEffectLevel.READ_ONLY, lowerRes.sideEffectLevel());
                    assertEquals("\"READ_ONLY\"", MAPPER.writeValueAsString(lowerRes.sideEffectLevel()));

                    ToolMetadataPatch writePatch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.readTree("{\"side_effect_level\":\"write\"}"));
                    AdminToolResponse writeRes =
                            ctx.toolGovernanceService()
                                    .updateToolMetadata(admin, "tool_se", writePatch);
                    assertEquals(ToolSideEffectLevel.WRITE, writeRes.sideEffectLevel());
                    assertEquals("\"WRITE\"", MAPPER.writeValueAsString(writeRes.sideEffectLevel()));

                    DomainException ex =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ToolMetadataPatch.fromJsonNode(
                                                    MAPPER.readTree(
                                                            "{\"side_effect_level\":\"DANGEROUS\"}")));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
                    assertEquals("mcp_tool_metadata_invalid", ex.getCode());
                });
    }
}
