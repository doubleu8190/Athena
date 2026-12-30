package com.athena.tool.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.mcp.McpPostgresTestSupport;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.model.AuthContext;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolResumeSupport;
import com.athena.tool.runtime.ToolProvider.ToolDescriptor;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ToolIdempotencyPolicyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void toolMetadataPatchParsesSupportsIdempotencyKeyStrictly() throws Exception {
        DomainException emptyPatch =
                assertThrows(
                        DomainException.class,
                        () -> ToolMetadataPatch.fromJsonNode(MAPPER.readTree("{}")));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, emptyPatch.getStatus());
        assertEquals("mcp_request_invalid", emptyPatch.getCode());

        ToolMetadataPatch missing =
                ToolMetadataPatch.fromJsonNode(MAPPER.readTree("{\"requires_approval\": true}"));
        assertFalse(missing.supportsIdempotencyKeySet());

        ToolMetadataPatch enabled =
                ToolMetadataPatch.fromJsonNode(
                        MAPPER.readTree("{\"supports_idempotency_key\": true}"));
        assertTrue(enabled.supportsIdempotencyKeySet());
        assertEquals(Boolean.TRUE, enabled.supportsIdempotencyKey());

        ToolMetadataPatch disabled =
                ToolMetadataPatch.fromJsonNode(
                        MAPPER.readTree("{\"supports_idempotency_key\": false}"));
        assertTrue(disabled.supportsIdempotencyKeySet());
        assertEquals(Boolean.FALSE, disabled.supportsIdempotencyKey());

        DomainException explicitNull =
                assertThrows(
                        DomainException.class,
                        () ->
                                ToolMetadataPatch.fromJsonNode(
                                        MAPPER.readTree("{\"supports_idempotency_key\": null}")));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, explicitNull.getStatus());
        assertEquals("mcp_request_invalid", explicitNull.getCode());

        DomainException invalidType =
                assertThrows(
                        DomainException.class,
                        () ->
                                ToolMetadataPatch.fromJsonNode(
                                        MAPPER.readTree("{\"supports_idempotency_key\": \"yes\"}")));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, invalidType.getStatus());
        assertEquals("mcp_request_invalid", invalidType.getCode());
    }

    @Test
    void toAdminResponseAndToolResumeSupportPreserveSupportsIdempotencyKeyAndIdempotencyKey() {
        McpToolEntity row = new McpToolEntity();
        row.setId("tool_1");
        row.setServerId("srv_1");
        row.setRemoteName("pay_submit");
        row.setFunctionName("mcp__srv_1__pay_submit");
        row.setDescription("提交打款");
        row.setInputSchema(Map.of("type", "object"));
        row.setOutputSchema(Map.of("type", "object"));
        row.setRequiresApproval(true);
        row.setSideEffectLevel(ToolSideEffectLevel.WRITE);
        row.setSupportsIdempotencyKey(true);
        row.setCreatedAt(Instant.parse("2026-06-01T00:00:00Z"));

        AdminToolResponse resp = com.athena.tool.model.ToolModels.toAdminResponse(row);
        assertTrue(resp.supportsIdempotencyKey());

        ToolDescriptor descriptor =
                new ToolDescriptor(
                        "tool_1",
                        "mcp__srv_1__pay_submit",
                        null,
                        true,
                        false,
                        "srv_1",
                        Set.of(),
                        "write",
                        Map.of("type", "object"),
                        true);
        assertTrue(descriptor.supportsIdempotencyKey());

        NodeContext nodeCtx =
                NodeContexts.minimal("th_1", "run_1", "", "ckpt_1", "task_1", 0, Map.of(), () -> false);
        ToolInvocation initial =
                new ToolInvocation(
                                "tool_1",
                                "mcp__srv_1__pay_submit",
                                "call_1",
                                "mcp",
                                0,
                                "srv_1",
                                Set.of(),
                                "write",
                                true,
                                false,
                                Map.of("type", "object"),
                                Map.of("amount", 100),
                                Map.of("amount", 100),
                                Map.of(),
                                Set.of(),
                                false,
                                false,
                                null,
                                null,
                                null,
                                nodeCtx,
                                0,
                                null,
                                true,
                                null)
                        .withIdempotencyKey("idem_key_123");

        ToolInvocation resumed =
                ToolResumeSupport.applyResumeDecision(
                        initial,
                        Map.of(
                                "decision",
                                "edited_approved",
                                "edited_arguments",
                                Map.of("amount", 200),
                                "approved_by",
                                "usr_1"));
        assertTrue(resumed.supportsIdempotencyKey());
        assertEquals("idem_key_123", resumed.idempotencyKey());
        assertTrue(resumed.resumedAfterEdit());
        assertEquals(200, resumed.arguments().get("amount"));
    }

    @Test
    void insertBatchPersistsDefaultFalseAndUpdateToolMetadataValidatesAndPersists()
            throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "tool_idem_policy",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");

                    McpServerEntity server = new McpServerEntity();
                    server.setId("srv_http_1");
                    server.setName("HTTP Pay Server");
                    server.setTransport(McpTransport.STREAMABLE_HTTP);
                    server.setConfig(new StreamableHttpConfig("https://pay.example.com/mcp"));
                    server.setConfigVersion(1);
                    server.setEnabled(true);
                    server.setVisibilityScope(VisibilityScope.COMPANY);
                    server.setCreatedBy(admin.user().id());
                    server.setCreatedAt(ctx.clock().instant());
                    server.setUpdatedAt(ctx.clock().instant());
                    ctx.serverMapper().insert(server);

                    McpToolEntity tool = new McpToolEntity();
                    tool.setId("tool_pay_1");
                    tool.setServerId(server.getId());
                    tool.setRemoteName("pay_submit");
                    tool.setFunctionName("mcp__srv_http_1__pay_submit");
                    tool.setDescription("提交付款");
                    tool.setInputSchema(Map.of("type", "object"));
                    tool.setOutputSchema(Map.of("type", "object"));
                    tool.setRequiresApproval(false);
                    tool.setSideEffectLevel(ToolSideEffectLevel.WRITE);
                    tool.setApprovalSummaryTemplate("确认提交付款");
                    tool.setResultSummaryTemplate("付款已提交");
                    tool.setCreatedAt(ctx.clock().instant());
                    ctx.toolMapper().insertBatch(List.of(tool));

                    McpToolEntity persisted = ctx.toolMapper().selectById(tool.getId());
                    assertFalse(Boolean.TRUE.equals(persisted.getSupportsIdempotencyKey()));

                    com.baomidou.mybatisplus.core.MybatisConfiguration cfg =
                            new com.baomidou.mybatisplus.core.MybatisConfiguration();
                    cfg.setMapUnderscoreToCamelCase(true);
                    cfg.setDefaultEnumTypeHandler(
                            com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler.class);
                    cfg.addMapper(com.athena.auth.mapper.AuthSessionMapper.class);
                    cfg.addMapper(com.athena.org.mapper.UserMapper.class);
                    com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean fb =
                            new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();
                    fb.setDataSource(ctx.dataSource());
                    fb.setConfiguration(cfg);
                    org.mybatis.spring.SqlSessionTemplate tpl =
                            new org.mybatis.spring.SqlSessionTemplate(fb.getObject());
                    com.athena.auth.service.SuperAdminSessionVerifier verifier =
                            new com.athena.auth.service.SuperAdminSessionVerifier(
                                    tpl.getMapper(com.athena.auth.mapper.AuthSessionMapper.class),
                                    new com.athena.org.service.UserLookupService(
                                            tpl.getMapper(com.athena.org.mapper.UserMapper.class)),
                                    ctx.clock());

                    ToolGovernanceService governance =
                            new ToolGovernanceService(
                                    ctx.serverMapper(),
                                    ctx.toolMapper(),
                                    verifier,
                                    ctx.transactionTemplate(),
                                    null);

                    // 构造 supportsIdempotencyKey=null 的 patch 验证服务层仍会拒绝并返回 422 mcp_tool_policy_invalid
                    ToolMetadataPatch nullPatch =
                            new ToolMetadataPatch(
                                    false, null, false, null, true, null, false, null, false, null,
                                    false, null);
                    DomainException nullErr =
                            assertThrows(
                                    DomainException.class,
                                    () -> governance.updateToolMetadata(admin, tool.getId(), nullPatch));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, nullErr.getStatus());
                    assertEquals("mcp_tool_policy_invalid", nullErr.getCode());

                    // 合法更新为 true 并回读
                    ToolMetadataPatch enablePatch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.readTree("{\"supports_idempotency_key\": true}"));
                    AdminToolResponse enabledResp =
                            governance.updateToolMetadata(admin, tool.getId(), enablePatch);
                    assertTrue(enabledResp.supportsIdempotencyKey());
                    assertTrue(ctx.toolMapper().selectById(tool.getId()).getSupportsIdempotencyKey());

                    // 合法更新为 false 并回读
                    ToolMetadataPatch disablePatch =
                            ToolMetadataPatch.fromJsonNode(
                                    MAPPER.readTree("{\"supports_idempotency_key\": false}"));
                    AdminToolResponse disabledResp =
                            governance.updateToolMetadata(admin, tool.getId(), disablePatch);
                    assertFalse(disabledResp.supportsIdempotencyKey());
                    assertFalse(ctx.toolMapper().selectById(tool.getId()).getSupportsIdempotencyKey());
                });
    }
}
