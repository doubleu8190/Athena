package com.athena.mcp.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.SecretPurpose;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.mcp.McpPostgresTestSupport;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpServerToolListResponse;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class McpServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void patchDistinguishesOmittedFieldsFromExplicitClears() {
        var body =
                MAPPER.createObjectNode().put("expected_config_version", 4).put("rediscover", false);
        var omitted = McpServerPatchRequest.fromJsonNode(body);
        assertFalse(omitted.hasMutation());
        assertFalse(omitted.ownerDepartmentIdSet());
        assertFalse(omitted.visibilityGrantsSet());

        body.putNull("owner_department_id").putNull("visibility_grants");
        var clear = McpServerPatchRequest.fromJsonNode(body);
        assertTrue(clear.hasMutation());
        assertTrue(clear.ownerDepartmentIdSet());
        assertTrue(clear.visibilityGrantsSet());
        assertNull(clear.ownerDepartmentId());
        assertNull(clear.visibilityGrants());

        for (String key : List.of("secrets_upsert", "secrets_remove")) {
            var secrets = MAPPER.createObjectNode().put("expected_config_version", 4).putNull(key);
            assertTrue(McpServerPatchRequest.fromJsonNode(secrets).hasMutation());
        }
        var rediscover =
                MAPPER.createObjectNode().put("expected_config_version", 4).put("rediscover", true);
        assertTrue(McpServerPatchRequest.fromJsonNode(rediscover).hasMutation());
    }

    @Test
    void patchRejectsUnknownFieldsAndWrongJsonTypes() throws Exception {
        for (String field :
                List.of(
                        "\"unknown\":true",
                        "\"name\":null",
                        "\"config\":null",
                        "\"visibility_scope\":null",
                        "\"enabled\":null",
                        "\"enabled\":\"true\"",
                        "\"rediscover\":null",
                        "\"owner_department_id\":3",
                        "\"secrets_upsert\":{\"TOKEN\":1}",
                        "\"secrets_remove\":[1]",
                        "\"visibility_grants\":[false]")) {
            var body = MAPPER.readTree("{\"expected_config_version\":1," + field + "}");
            DomainException error =
                    assertThrows(
                            DomainException.class,
                            () -> McpServerPatchRequest.fromJsonNode(body),
                            field);
            assertEquals("mcp_request_invalid", error.getCode(), field);
        }
    }

    @Test
    void nullableColumnsClearedViaUpdateByIdUseAlwaysStrategy() throws Exception {
        for (String fieldName :
                List.of(
                        "ownerDepartmentId",
                        "secretsCiphertext",
                        "secretsNonce",
                        "secretsKeyVersion")) {
            TableField annotation =
                    McpServerEntity.class.getDeclaredField(fieldName).getAnnotation(TableField.class);
            assertNotNull(annotation, fieldName);
            assertEquals(FieldStrategy.ALWAYS, annotation.updateStrategy(), fieldName);
        }
        TableField kbDept =
                KnowledgeBaseEntity.class
                        .getDeclaredField("ownerDepartmentId")
                        .getAnnotation(TableField.class);
        assertNotNull(kbDept);
        assertEquals(FieldStrategy.ALWAYS, kbDept.updateStrategy());

        TableField subagentDept =
                SubagentEntity.class
                        .getDeclaredField("ownerDepartmentId")
                        .getAnnotation(TableField.class);
        assertNotNull(subagentDept);
        assertEquals(FieldStrategy.ALWAYS, subagentDept.updateStrategy());
    }

    @Test
    void mcpServerConfigJsonbRoundTripPreservesWireFormatWithoutDiscriminator() throws Exception {
        ObjectMapper jsonbMapper = JacksonConfig.createJsonbMapper();

        StreamableHttpConfig httpConfig = new StreamableHttpConfig("https://mcp.example.com/rpc");
        String httpJson = jsonbMapper.writeValueAsString(httpConfig);
        JsonNode httpNode = jsonbMapper.readTree(httpJson);
        assertEquals("https://mcp.example.com/rpc", httpNode.get("url").asText());
        assertFalse(httpNode.has("transport"));
        assertFalse(httpNode.has("secret_purpose"));
        assertEquals(httpConfig, jsonbMapper.readValue(httpJson, McpServerConfig.class));

        StdioConfig stdioNoCwd =
                new StdioConfig("/usr/bin/python3", List.of("srv.py", "--stdio"), null);
        String stdioJson = jsonbMapper.writeValueAsString(stdioNoCwd);
        JsonNode stdioNode = jsonbMapper.readTree(stdioJson);
        assertEquals("/usr/bin/python3", stdioNode.get("command").asText());
        assertEquals(2, stdioNode.get("args").size());
        assertFalse(stdioNode.has("cwd"));
        assertFalse(stdioNode.has("transport"));
        assertEquals(stdioNoCwd, jsonbMapper.readValue(stdioJson, McpServerConfig.class));

        String legacyStdioJson =
                "{\"command\":\"/usr/bin/python3\",\"args\":[\"srv.py\"],\"cwd\":null,\"legacy_extra\":1}";
        assertEquals(
                new StdioConfig("/usr/bin/python3", List.of("srv.py"), null),
                jsonbMapper.readValue(legacyStdioJson, McpServerConfig.class));

        assertThrows(
                JsonMappingException.class,
                () -> jsonbMapper.readValue("{}", McpServerConfig.class));
        assertThrows(
                JsonMappingException.class,
                () ->
                        jsonbMapper.readValue(
                                "{\"url\":\"https://a.example.com\",\"command\":\"/usr/bin/python3\"}",
                                McpServerConfig.class));
    }

    @Test
    void mcpServerEntityRequireConfigValidatesTransportConsistency() {
        McpServerEntity entity = new McpServerEntity();
        entity.setTransport(McpTransport.STREAMABLE_HTTP);
        entity.setConfig(new StdioConfig("/usr/bin/python3", List.of("srv.py"), null));

        DomainException mismatch = assertThrows(DomainException.class, entity::requireConfig);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, mismatch.getStatus());
        assertEquals("mcp_config_invalid", mismatch.getCode());

        entity.setConfig(null);
        DomainException missing = assertThrows(DomainException.class, entity::requireConfig);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, missing.getStatus());
        assertEquals("mcp_config_invalid", missing.getCode());
    }

    @Test
    void mcpServerConfigTypeHandlerAndSelectActiveByIdForUpdateRoundTripInPostgres()
            throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_cfg_rt",
                ctx -> {
                    AuthContext admin = McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");

                    McpServerEntity httpEntity = new McpServerEntity();
                    httpEntity.setId("mcp_http_rt");
                    httpEntity.setName("HTTP RT");
                    httpEntity.setTransport(McpTransport.STREAMABLE_HTTP);
                    httpEntity.setConfig(new StreamableHttpConfig("https://mcp.example.com/rpc"));
                    httpEntity.setConfigVersion(1);
                    httpEntity.setEnabled(true);
                    httpEntity.setVisibilityScope(VisibilityScope.COMPANY);
                    httpEntity.setCreatedBy(admin.user().id());
                    httpEntity.setCreatedAt(ctx.clock().instant());
                    httpEntity.setUpdatedAt(ctx.clock().instant());
                    ctx.serverMapper().insert(httpEntity);

                    McpServerEntity stdioEntity = new McpServerEntity();
                    stdioEntity.setId("mcp_stdio_rt");
                    stdioEntity.setName("STDIO RT");
                    stdioEntity.setTransport(McpTransport.STDIO);
                    stdioEntity.setConfig(
                            new StdioConfig("/usr/bin/python3", List.of("srv.py"), "/tmp"));
                    stdioEntity.setConfigVersion(1);
                    stdioEntity.setEnabled(true);
                    stdioEntity.setVisibilityScope(VisibilityScope.COMPANY);
                    stdioEntity.setCreatedBy(admin.user().id());
                    stdioEntity.setCreatedAt(ctx.clock().instant());
                    stdioEntity.setUpdatedAt(ctx.clock().instant());
                    ctx.serverMapper().insert(stdioEntity);

                    McpServerEntity lockedHttp =
                            ctx.transactionTemplate()
                                    .execute(
                                            status ->
                                                    ctx.serverMapper()
                                                            .selectActiveByIdForUpdate("mcp_http_rt"));
                    assertNotNull(lockedHttp);
                    assertEquals(
                            new StreamableHttpConfig("https://mcp.example.com/rpc"),
                            lockedHttp.requireConfig());

                    McpServerEntity lockedStdio =
                            ctx.transactionTemplate()
                                    .execute(
                                            status ->
                                                    ctx.serverMapper()
                                                            .selectActiveByIdForUpdate("mcp_stdio_rt"));
                    assertNotNull(lockedStdio);
                    assertEquals(
                            new StdioConfig("/usr/bin/python3", List.of("srv.py"), "/tmp"),
                            lockedStdio.requireConfig());
                });
    }

    @Test
    void registerAndPatchSecretsPreservesUnmentionedSecretsAndNeverExposesPlaintext()
            throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_sec_patch",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    List<String> args =
                            McpPostgresTestSupport.stdioMcpScriptArgs(
                                    "[{\"name\":\"search_docs\",\"description\":\"搜索文档\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\"}}}}]");

                    McpServerResponse created =
                            ctx.mcpService()
                                    .registerMcp(
                                            admin,
                                            new McpServerCreateRequest(
                                                    "Docs MCP",
                                                    McpTransport.STDIO,
                                                    null,
                                                    "/bin/sh",
                                                    args,
                                                    "/tmp",
                                                    Map.of("AUTH_TOKEN", "top-secret", "TENANT_ID", "t1"),
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null));
                    assertEquals("Docs MCP", created.name());
                    assertEquals(
                            List.of(
                                    new McpSecretMetadataResponse("AUTH_TOKEN", true),
                                    new McpSecretMetadataResponse("TENANT_ID", true)),
                            created.secrets());

                    McpServerEntity stored = ctx.serverMapper().selectById(created.id());
                    assertNotNull(stored.getSecretsCiphertext());
                    Map<String, String> decrypted =
                            ctx.secretCipher()
                                    .open(
                                            stored.getId(),
                                            SecretPurpose.STDIO_ENVIRONMENT,
                                            stored.getSecretsCiphertext(),
                                            stored.getSecretsNonce(),
                                            stored.getSecretsKeyVersion());
                    assertEquals(Map.of("AUTH_TOKEN", "top-secret", "TENANT_ID", "t1"), decrypted);

                    String patchJson =
                            """
                            {
                              "expected_config_version": 1,
                              "secrets_upsert": {"API_KEY": "new-key"},
                              "secrets_remove": ["TENANT_ID"]
                            }
                            """;
                    McpServerPatchRequest patch =
                            McpServerPatchRequest.fromJsonNode(MAPPER.readTree(patchJson));
                    McpServerResponse patched = ctx.mcpService().patchMcp(admin, created.id(), patch);

                    assertEquals(2, patched.configVersion());
                    assertEquals(
                            List.of(
                                    new McpSecretMetadataResponse("API_KEY", true),
                                    new McpSecretMetadataResponse("AUTH_TOKEN", true)),
                            patched.secrets());

                    McpServerEntity afterPatch = ctx.serverMapper().selectById(created.id());
                    assertEquals(
                            Map.of("AUTH_TOKEN", "top-secret", "API_KEY", "new-key"),
                            ctx.mcpService().decryptServerSecrets(afterPatch));

                    McpServerToolListResponse toolsResp =
                            ctx.mcpService().listServerTools(admin, created.id(), 1, 20);
                    assertEquals(1L, toolsResp.total());
                    assertEquals("search_docs", toolsResp.items().get(0).remoteName());
                    assertEquals(
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("items", Map.of("type", "array"))),
                            toolsResp.items().get(0).outputSchema());
                });
    }

    @Test
    void rediscoverAlignsToolsIncrementallyPreservingIdAndApprovalMetadata() throws Exception {
        Path toolsFile = Files.createTempFile("athena-mcp-tools-", ".json");
        try {
            Files.writeString(
                    toolsFile,
                    "[{\"name\":\"approve_leave\",\"description\":\"旧描述\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\",\"properties\":{\"ticket_id\":{\"type\":\"string\"}}}},"
                            + "{\"name\":\"legacy_tool\",\"description\":\"下线工具\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]");

            McpPostgresTestSupport.withIsolatedSchema(
                    "mcp_rediscover",
                    ctx -> {
                        AuthContext admin =
                                McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                        List<String> args =
                                McpPostgresTestSupport.stdioMcpFileBackedScriptArgs(
                                        toolsFile.toAbsolutePath().toString());

                        McpServerResponse created =
                                ctx.mcpService()
                                        .registerMcp(
                                                admin,
                                                new McpServerCreateRequest(
                                                        "HR MCP",
                                                        McpTransport.STDIO,
                                                        null,
                                                        "/bin/sh",
                                                        args,
                                                        "/tmp",
                                                        Map.of("HR_TOKEN", "sec-1"),
                                                        VisibilityScope.COMPANY,
                                                        null,
                                                        null));

                        McpToolEntity surviving =
                                ctx.toolMapper()
                                        .selectOne(
                                                new LambdaQueryWrapper<McpToolEntity>()
                                                        .eq(McpToolEntity::getServerId, created.id())
                                                        .eq(
                                                                McpToolEntity::getRemoteName,
                                                                "approve_leave"));
                        assertNotNull(surviving);
                        String originalId = surviving.getId();
                        String originalFunctionName = surviving.getFunctionName();
                        surviving.setRequiresApproval(true);
                        surviving.setDisplayName("审批请假");
                        surviving.setApprovalSummaryTemplate("批准 [(${fmt(args['employee'])})] 的请假申请");
                        ctx.toolMapper().updateById(surviving);

                        Files.writeString(
                                toolsFile,
                                "[{\"name\":\"approve_leave\",\"description\":\"新描述：审批员工请假\",\"inputSchema\":{\"type\":\"object\",\"required\":[\"employee\"]},\"outputSchema\":{\"type\":\"object\",\"properties\":{\"ticket_id\":{\"type\":\"string\"},\"approved\":{\"type\":\"boolean\"}},\"required\":[\"ticket_id\"]}},"
                                        + "{\"name\":\"list_holidays\",\"description\":\"查询节假日\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]");

                        McpServerResponse rediscovered =
                                ctx.mcpService().rediscoverMcp(admin, created.id());
                        assertEquals(2, rediscovered.configVersion());

                        List<McpToolEntity> afterTools =
                                ctx.toolMapper()
                                        .selectList(
                                                new LambdaQueryWrapper<McpToolEntity>()
                                                        .eq(McpToolEntity::getServerId, created.id()));
                        assertEquals(2, afterTools.size());
                        assertTrue(
                                afterTools.stream()
                                        .noneMatch(t -> "legacy_tool".equals(t.getRemoteName())));

                        McpToolEntity updated =
                                afterTools.stream()
                                        .filter(t -> "approve_leave".equals(t.getRemoteName()))
                                        .findFirst()
                                        .orElseThrow();
                        assertEquals(originalId, updated.getId());
                        assertEquals(originalFunctionName, updated.getFunctionName());
                        assertTrue(updated.getRequiresApproval());
                        assertEquals("审批请假", updated.getDisplayName());
                        assertEquals("批准 [(${fmt(args['employee'])})] 的请假申请", updated.getApprovalSummaryTemplate());
                        assertEquals("新描述：审批员工请假", updated.getDescription());

                        McpToolEntity added =
                                afterTools.stream()
                                        .filter(t -> "list_holidays".equals(t.getRemoteName()))
                                .findFirst()
                                .orElseThrow();
                        assertFalse(added.getRequiresApproval());
                    });
        } finally {
            Files.deleteIfExists(toolsFile);
        }
    }

    @Test
    void rediscoverUpdateDiscoveredFieldsPreservesInterleavedAdminApprovalMetadata()
            throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_rediscover_race",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    List<String> args =
                            McpPostgresTestSupport.stdioMcpScriptArgs(
                                    "[{\"name\":\"approve_leave\",\"description\":\"初始描述\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]");

                    McpServerResponse created =
                            ctx.mcpService()
                                    .registerMcp(
                                            admin,
                                            new McpServerCreateRequest(
                                                    "Race MCP",
                                                    McpTransport.STDIO,
                                                    null,
                                                    "/bin/sh",
                                                    args,
                                                    "/tmp",
                                                    Map.of(),
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null));

                    // 1. 模拟重新发现先读取到 displayName/approvalSummaryTemplate 为 NULL 的旧快照
                    McpToolEntity staleSnapshot =
                            ctx.toolMapper()
                                    .selectOne(
                                            new LambdaQueryWrapper<McpToolEntity>()
                                                    .eq(McpToolEntity::getServerId, created.id())
                                                    .eq(
                                                            McpToolEntity::getRemoteName,
                                                            "approve_leave"));
                    assertNotNull(staleSnapshot);
                    assertNull(staleSnapshot.getDisplayName());
                    assertNull(staleSnapshot.getApprovalSummaryTemplate());

                    // 2. 交错写入：管理员在重新发现写回前保存了审批展示信息与开关
                    McpToolEntity adminEdit = ctx.toolMapper().selectById(staleSnapshot.getId());
                    adminEdit.setRequiresApproval(true);
                    adminEdit.setDisplayName("审批请假");
                    adminEdit.setApprovalSummaryTemplate("批准 [(${fmt(args['employee'])})] 的请假申请");
                    ctx.toolMapper().updateById(adminEdit);

                    // 3. 重新发现仅更新发现字段（description、input_schema 与 output_schema），不得将旧 NULL 写回
                    Map<String, Object> newSchema =
                            Map.of("type", "object", "required", List.of("employee"));
                    Map<String, Object> newOutputSchema =
                            Map.of("type", "object", "properties", Map.of("ticket_id", Map.of("type", "string")));
                    int affected =
                            ctx.toolMapper()
                                    .updateDiscoveredFields(
                                            staleSnapshot.getId(), "重新发现后的新描述", newSchema, newOutputSchema);
                    assertEquals(1, affected);

                    McpToolEntity after = ctx.toolMapper().selectById(staleSnapshot.getId());
                    assertEquals("重新发现后的新描述", after.getDescription());
                    assertEquals(newSchema, after.getInputSchema());
                    assertEquals(newOutputSchema, after.getOutputSchema());
                    assertTrue(after.getRequiresApproval());
                    assertEquals("审批请假", after.getDisplayName());
                    assertEquals("批准 [(${fmt(args['employee'])})] 的请假申请", after.getApprovalSummaryTemplate());
                });
    }

    @Test
    void unregisterClearsSecretsAndAllowsNameReuseWhileActiveConflictThrows409() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_unreg",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    List<String> args = McpPostgresTestSupport.stdioMcpScriptArgs("[]");

                    McpServerCreateRequest req =
                            new McpServerCreateRequest(
                                    "SharedName",
                                    McpTransport.STDIO,
                                    null,
                                    "/bin/sh",
                                    args,
                                    "/tmp",
                                    Map.of("API_TOKEN", "s1"),
                                    VisibilityScope.COMPANY,
                                    null,
                                    null);
                    McpServerResponse first = ctx.mcpService().registerMcp(admin, req);

                    DomainException conflict =
                            assertThrows(
                                    DomainException.class,
                                    () -> ctx.mcpService().registerMcp(admin, req));
                    assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
                    assertEquals("mcp_server_name_conflict", conflict.getCode());

                    ctx.mcpService().unregisterMcp(admin, first.id());
                    McpServerEntity deleted = ctx.serverMapper().selectById(first.id());
                    assertNotNull(deleted.getDeletedAt());
                    assertFalse(deleted.getEnabled());
                    assertNull(deleted.getSecretsCiphertext());
                    assertNull(deleted.getSecretsNonce());
                    assertNull(deleted.getSecretsKeyVersion());

                    // 软删除后同名可复用
                    McpServerResponse recreated = ctx.mcpService().registerMcp(admin, req);
                    assertEquals("SharedName", recreated.name());
                });
    }

    @Test
    void patchVisibilityToCompanyAndRemovingLastSecretClearsNullableFields() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_patch_nulls",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    McpPostgresTestSupport.seedDepartment(ctx, "dept_hr", "人力资源");
                    List<String> args = McpPostgresTestSupport.stdioMcpScriptArgs("[]");

                    McpServerResponse created =
                            ctx.mcpService()
                                    .registerMcp(
                                            admin,
                                            new McpServerCreateRequest(
                                                    "DeptOps",
                                                    McpTransport.STDIO,
                                                    null,
                                                    "/bin/sh",
                                                    args,
                                                    "/tmp",
                                                    Map.of("TOKEN", "abc"),
                                                    VisibilityScope.DEPARTMENT,
                                                    "dept_hr",
                                                    null));
                    assertEquals("dept_hr", created.ownerDepartmentId());

                    String patchJson =
                            """
                            {
                              "expected_config_version": 1,
                              "visibility_scope": "company",
                              "secrets_remove": ["TOKEN"]
                            }
                            """;
                    McpServerPatchRequest patch =
                            McpServerPatchRequest.fromJsonNode(MAPPER.readTree(patchJson));
                    McpServerResponse patched = ctx.mcpService().patchMcp(admin, created.id(), patch);

                    assertEquals(2, patched.configVersion());
                    assertEquals(VisibilityScope.COMPANY, patched.visibilityScope());
                    assertNull(patched.ownerDepartmentId());
                    assertTrue(patched.secrets().isEmpty());

                    McpServerEntity stored = ctx.serverMapper().selectById(created.id());
                    assertNull(stored.getOwnerDepartmentId());
                    assertNull(stored.getSecretsCiphertext());
                    assertNull(stored.getSecretsNonce());
                    assertNull(stored.getSecretsKeyVersion());
                });
    }

    @Test
    void nonAdminRejectedWith403AndVersionConflictThrows409() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_authz_cas",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    AuthContext member =
                            McpPostgresTestSupport.seedUserWithSession(
                                    ctx, "usr_m", "ses_m", UserRole.MEMBER);

                    DomainException forbidden =
                            assertThrows(
                                    DomainException.class,
                                    () -> ctx.mcpService().listMcpServers(member, 1, 20));
                    assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());
                    assertEquals("mcp_admin_required", forbidden.getCode());

                    List<String> args = McpPostgresTestSupport.stdioMcpScriptArgs("[]");
                    McpServerResponse created =
                            ctx.mcpService()
                                    .registerMcp(
                                            admin,
                                            new McpServerCreateRequest(
                                                    "CAS MCP",
                                                    McpTransport.STDIO,
                                                    null,
                                                    "/bin/sh",
                                                    args,
                                                    "/tmp",
                                                    Map.of(),
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null));

                    DomainException casConflict =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.mcpService()
                                                    .setMcpEnabled(admin, created.id(), false, 99));
                    assertEquals(HttpStatus.CONFLICT, casConflict.getStatus());
                    assertEquals("mcp_config_version_conflict", casConflict.getCode());
                });
    }

    @Test
    void registerRejectsToolsMissingOutputSchema() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_missing_out",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    List<String> args =
                            McpPostgresTestSupport.stdioMcpScriptArgs(
                                    "[{\"name\":\"legacy\",\"description\":\"无输出Schema\",\"inputSchema\":{\"type\":\"object\"}}]");
                    DomainException ex =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.mcpService()
                                                    .registerMcp(
                                                            admin,
                                                            new McpServerCreateRequest(
                                                                    "Invalid Output MCP",
                                                                    McpTransport.STDIO,
                                                                    null,
                                                                    "/bin/sh",
                                                                    args,
                                                                    "/tmp",
                                                                    Map.of(),
                                                                    VisibilityScope.COMPANY,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
                    assertEquals("mcp_discovery_output_schema_invalid", ex.getCode());
                });
    }

    @Test
    void registerAndRediscoverSyncToolsAtDiscoveryLimitAndBatchInsert() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_batch_tools",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    int discoveryLimit = McpTransportClient.MAX_DISCOVERED_TOOLS;
                    Path toolsFile = Files.createTempFile("mcp-batch-tools-", ".json");
                    try {
                        List<Map<String, Object>> initialTools = new ArrayList<>(discoveryLimit);
                        for (int i = 0; i < discoveryLimit; i++) {
                            initialTools.add(
                                    Map.of(
                                            "name",
                                            String.format("tool_%03d", i),
                                            "description",
                                            "初始工具 " + i,
                                            "inputSchema",
                                            Map.of("type", "object"),
                                            "outputSchema",
                                            Map.of("type", "object")));
                        }
                        Files.writeString(toolsFile, MAPPER.writeValueAsString(initialTools));

                        List<String> args =
                                McpPostgresTestSupport.stdioMcpFileBackedScriptArgs(
                                        toolsFile.toString());
                        McpServerResponse created =
                                ctx.mcpService()
                                        .registerMcp(
                                                admin,
                                                new McpServerCreateRequest(
                                                        "Batch Tools MCP",
                                                        McpTransport.STDIO,
                                                        null,
                                                        "/bin/sh",
                                                        args,
                                                        "/tmp",
                                                        Map.of(),
                                                        VisibilityScope.COMPANY,
                                                        null,
                                                        null));

                        List<McpToolEntity> inserted =
                                ctx.toolMapper()
                                        .selectList(
                                                new LambdaQueryWrapper<McpToolEntity>()
                                                        .eq(
                                                                McpToolEntity::getServerId,
                                                                created.id()));
                        assertEquals(discoveryLimit, inserted.size());

                        // 构造第二批工具清单：淘汰前 190 个旧工具，保留最后 10 个并更新描述，新增 190 个新工具
                        List<Map<String, Object>> nextTools = new ArrayList<>(discoveryLimit);
                        for (int i = 190; i < discoveryLimit; i++) {
                            nextTools.add(
                                    Map.of(
                                            "name",
                                            String.format("tool_%03d", i),
                                            "description",
                                            "保留更新工具 " + i,
                                            "inputSchema",
                                            Map.of("type", "object"),
                                            "outputSchema",
                                            Map.of("type", "object")));
                        }
                        for (int i = discoveryLimit; i < discoveryLimit + 190; i++) {
                            nextTools.add(
                                    Map.of(
                                            "name",
                                            String.format("tool_%03d", i),
                                            "description",
                                            "新增工具 " + i,
                                            "inputSchema",
                                            Map.of("type", "object"),
                                            "outputSchema",
                                            Map.of("type", "object")));
                        }
                        Files.writeString(toolsFile, MAPPER.writeValueAsString(nextTools));

                        String patchJson =
                                "{\"expected_config_version\":1,\"rediscover\":true}";
                        McpServerPatchRequest patch =
                                McpServerPatchRequest.fromJsonNode(MAPPER.readTree(patchJson));
                        McpServerResponse patched =
                                ctx.mcpService().patchMcp(admin, created.id(), patch);
                        assertEquals(2, patched.configVersion());

                        List<McpToolEntity> synced =
                                ctx.toolMapper()
                                        .selectList(
                                                new LambdaQueryWrapper<McpToolEntity>()
                                                        .eq(
                                                                McpToolEntity::getServerId,
                                                                created.id()));
                        assertEquals(discoveryLimit, synced.size());

                        Map<String, McpToolEntity> byRemoteName =
                                synced.stream()
                                        .collect(
                                                Collectors.toMap(
                                                        McpToolEntity::getRemoteName, t -> t));
                        assertFalse(byRemoteName.containsKey("tool_000"));
                        assertFalse(byRemoteName.containsKey("tool_189"));
                        assertEquals(
                                "保留更新工具 190",
                                byRemoteName.get("tool_190").getDescription());
                        assertEquals(
                                "新增工具 389",
                                byRemoteName.get("tool_389").getDescription());

                        // 直接验证 McpToolMapper.insertBatch 超过 200 条记录的真实 PostgreSQL 批量写库能力
                        ctx.toolMapper()
                                .delete(
                                        new LambdaQueryWrapper<McpToolEntity>()
                                                .eq(McpToolEntity::getServerId, created.id()));
                        int mapperBatchCount = 220;
                        List<McpToolEntity> batchEntities = new ArrayList<>(mapperBatchCount);
                        for (int i = 0; i < mapperBatchCount; i++) {
                            McpToolEntity entity = new McpToolEntity();
                            entity.setId(String.format("tool_batch_%03d", i));
                            entity.setServerId(created.id());
                            entity.setRemoteName(String.format("batch_remote_%03d", i));
                            entity.setFunctionName(String.format("mcp_batch_%03d", i));
                            entity.setDescription("批量工具 " + i);
                            entity.setInputSchema(Map.of("type", "object"));
                            entity.setOutputSchema(Map.of("type", "object"));
                            entity.setRequiresApproval(i % 2 == 0);
                            entity.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
                            entity.setCreatedAt(ctx.clock().instant());
                            batchEntities.add(entity);
                        }
                        ctx.toolMapper().insertBatch(batchEntities);

                        List<McpToolEntity> batchStored =
                                ctx.toolMapper()
                                        .selectList(
                                                new LambdaQueryWrapper<McpToolEntity>()
                                                        .eq(
                                                                McpToolEntity::getServerId,
                                                                created.id()));
                        assertEquals(mapperBatchCount, batchStored.size());
                        Map<String, McpToolEntity> storedByRemote =
                                batchStored.stream()
                                        .collect(
                                                Collectors.toMap(
                                                        McpToolEntity::getRemoteName, t -> t));
                        assertEquals(
                                "批量工具 0",
                                storedByRemote.get("batch_remote_000").getDescription());
                        assertEquals(
                                "批量工具 219",
                                storedByRemote.get("batch_remote_219").getDescription());
                    } finally {
                        Files.deleteIfExists(toolsFile);
                    }
                });
    }

    @Test
    void restrictedMcpServerIsolatesRuntimeFromSuperAdminWhileRemainingManageable() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_restricted",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    java.sql.Timestamp nowTs = java.sql.Timestamp.from(java.time.Instant.now());
                    ctx.jdbc().update(
                            "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                                    + " auth_provider, created_at, updated_at) "
                                    + "VALUES (?, ?, ?, ?, 'active', 'member', 'local', ?, ?)",
                            "usr_e2e", "e2e@test.local", "placeholder", "E2E测试员", nowTs, nowTs);
                    ctx.jdbc().update(
                            "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                                    + " auth_provider, created_at, updated_at) "
                                    + "VALUES (?, ?, ?, ?, 'active', 'member', 'local', ?, ?)",
                            "usr_other", "other@test.local", "placeholder", "普通成员", nowTs, nowTs);

                    List<String> args =
                            McpPostgresTestSupport.stdioMcpScriptArgs(
                                    "[{\"name\":\"ping\",\"description\":\"Ping\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"}}]");
                    McpServerResponse created =
                            ctx.mcpService()
                                    .registerMcp(
                                            admin,
                                            new McpServerCreateRequest(
                                                    "Restricted E2E MCP",
                                                    McpTransport.STDIO,
                                                    null,
                                                    "/bin/sh",
                                                    args,
                                                    "/tmp",
                                                    Map.of(),
                                                    VisibilityScope.RESTRICTED,
                                                    null,
                                                    List.of(
                                                            new com.athena.mcp.model.McpModels
                                                                    .VisibilityGrantRequest(
                                                                    com.athena.access.enums
                                                                            .GrantTargetType.USER,
                                                                    "usr_e2e",
                                                                    false))));
                    assertEquals(VisibilityScope.RESTRICTED, created.visibilityScope());
                    assertNull(created.ownerDepartmentId());

                    var target =
                            new com.athena.access.model.AccessModels.ResourceAccessTarget(
                                    com.athena.access.enums.ResourceType.MCP_SERVER,
                                    created.id(),
                                    VisibilityScope.RESTRICTED,
                                    "usr_sa",
                                    null);
                    assertTrue(ctx.accessPolicyService().canReadTarget("usr_e2e", target));
                    assertFalse(ctx.accessPolicyService().canReadTarget("usr_other", target));
                    assertFalse(ctx.accessPolicyService().canReadTarget("usr_sa", target));

                    assertEquals(1, ctx.mcpService().listMcpServers(admin, 1, 20).total());
                    assertEquals(created.id(), ctx.mcpService().getMcpServer(admin, created.id()).id());
                    ctx.mcpService().unregisterMcp(admin, created.id());
                });
    }
}
