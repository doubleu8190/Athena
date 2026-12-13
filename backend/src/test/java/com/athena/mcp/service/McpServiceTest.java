package com.athena.mcp.service;




import com.athena.mcp.enums.McpTransport;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.enums.SecretPurpose;
import com.athena.config.JacksonConfig;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.mcp.typehandler.McpServerConfigTypeHandler;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.subagent.entity.SubagentEntity;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;

class McpServiceTest {

    private static final byte[] KEY_32 =
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpServerMapper serverMapper;
    private McpToolMapper toolMapper;
    private AccessPolicyService accessPolicyService;
    private McpTransportClient transportClient;
    private AuthSessionMapper authSessionMapper;
    private UserMapper userMapper;
    private TransactionTemplate transactionTemplate;
    private SecretCipher secretCipher;
    private McpService service;
    private Instant now;
    private AtomicInteger seq;

    @BeforeEach
    void setUp() {
        serverMapper = mock(McpServerMapper.class);
        toolMapper = mock(McpToolMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        transportClient = mock(McpTransportClient.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        userMapper = mock(UserMapper.class);
        transactionTemplate = mock(TransactionTemplate.class);
        secretCipher = new SecretCipher(KEY_32, 1);
        now = Instant.parse("2026-06-01T00:00:00Z");
        seq = new AtomicInteger(1);

        when(transactionTemplate.execute(any()))
                .thenAnswer(
                        inv -> {
                            TransactionCallback<?> cb = inv.getArgument(0);
                            return cb.doInTransaction(mock(TransactionStatus.class));
                        });
        org.mockito.Mockito.doAnswer(
                        inv -> {
                            java.util.function.Consumer<TransactionStatus> cb =
                                    inv.getArgument(0);
                            cb.accept(mock(TransactionStatus.class));
                            return null;
                        })
                .when(transactionTemplate)
                .executeWithoutResult(any());

        service =
                new McpService(
                        serverMapper,
                        toolMapper,
                        accessPolicyService,
                        transportClient,
                        authSessionMapper,
                        userMapper,
                        transactionTemplate,
                        secretCipher,
                        prefix ->
                                prefix
                                        + "_"
                                        + String.format(
                                                "%032x", seq.getAndIncrement()),
                        Clock.fixed(now, ZoneOffset.UTC));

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
    void patchDistinguishesOmittedFieldsFromExplicitClears() {
        var body = MAPPER.createObjectNode().put("expected_config_version", 4).put("rediscover", false);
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
        var rediscover = MAPPER.createObjectNode().put("expected_config_version", 4).put("rediscover", true);
        assertTrue(McpServerPatchRequest.fromJsonNode(rediscover).hasMutation());
    }

    @Test
    void patchRejectsUnknownFieldsAndWrongJsonTypes() throws Exception {
        for (String field : List.of(
                "\"unknown\":true", "\"name\":null", "\"config\":null", "\"visibility_scope\":null",
                "\"enabled\":null", "\"enabled\":\"true\"", "\"rediscover\":null", "\"owner_department_id\":3",
                "\"secrets_upsert\":{\"TOKEN\":1}", "\"secrets_remove\":[1]", "\"visibility_grants\":[false]")) {
            var body = MAPPER.readTree("{\"expected_config_version\":1," + field + "}");
            DomainException error = assertThrows(DomainException.class,
                    () -> McpServerPatchRequest.fromJsonNode(body), field);
            assertEquals("mcp_request_invalid", error.getCode(), field);
        }
    }

    @Test
    void registerAndPatchSecretsPreservesUnmentionedSecretsAndNeverExposesPlaintext()
            throws Exception {
        when(accessPolicyService.resolveAndValidateVisibility(
                        anyString(),
                        eq(ResourceType.MCP_SERVER),
                        eq(VisibilityScope.COMPANY),
                        any(),
                        any(),
                        anyBoolean(),
                        any(),
                        anyBoolean()))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, List.of()));
        when(accessPolicyService.replaceResourceGrants(any(), any(), any())).thenReturn(List.of());
        when(transportClient.discover(any(), any()))
                .thenReturn(
                        List.of(
                                new DiscoveredMcpTool(
                                        "search_docs", "搜索文档", Map.of("type", "object"))));

        McpServerCreateRequest createReq =
                new McpServerCreateRequest(
                        "Docs MCP",
                        McpTransport.STREAMABLE_HTTP,
                        "https://mcp.corp.internal/rpc",
                        null,
                        null,
                        null,
                        Map.of("Authorization", "Bearer top-secret", "X-Tenant", "t1"),
                        VisibilityScope.COMPANY,
                        null,
                        null);
        McpServerResponse created = service.registerMcp(adminCtx(), createReq);
        assertEquals("Docs MCP", created.name());
        assertEquals(
                List.of(
                        new McpSecretMetadataResponse("Authorization", true),
                        new McpSecretMetadataResponse("X-Tenant", true)),
                created.secrets());

        // 验证落库实体已使用 SecretPurpose.HTTP_HEADERS 加密
        ArgumentCaptor<McpServerEntity> serverCaptor =
                ArgumentCaptor.forClass(McpServerEntity.class);
        verify(serverMapper).insert(serverCaptor.capture());
        McpServerEntity stored = serverCaptor.getValue();
        assertNotNull(stored.getSecretsCiphertext());
        Map<String, String> decrypted =
                secretCipher.open(
                        stored.getId(),
                        SecretPurpose.HTTP_HEADERS,
                        stored.getSecretsCiphertext(),
                        stored.getSecretsNonce(),
                        stored.getSecretsKeyVersion());
        assertEquals("Bearer top-secret", decrypted.get("Authorization"));
        assertEquals("t1", decrypted.get("X-Tenant"));

        // PATCH：更新 X-Api-Key，移除 X-Tenant，未提及的 Authorization 必须完整保留
        when(serverMapper.selectOne(any())).thenReturn(stored);
        when(serverMapper.selectActiveByIdForUpdate(stored.getId())).thenReturn(stored);
        when(accessPolicyService.listGrants(ResourceType.MCP_SERVER, stored.getId()))
                .thenReturn(List.of());

        String patchJson =
                """
                {
                  "expected_config_version": 1,
                  "secrets_upsert": {"X-Api-Key": "new-key"},
                  "secrets_remove": ["X-Tenant"]
                }
                """;
        McpServerPatchRequest patch =
                McpServerPatchRequest.fromJsonNode(MAPPER.readTree(patchJson));
        McpServerResponse patched = service.patchMcp(adminCtx(), stored.getId(), patch);

        assertEquals(2, patched.configVersion());
        assertEquals(
                List.of(
                        new McpSecretMetadataResponse("Authorization", true),
                        new McpSecretMetadataResponse("X-Api-Key", true)),
                patched.secrets());
        Map<String, String> afterPatchDecrypted =
                secretCipher.open(
                        stored.getId(),
                        SecretPurpose.HTTP_HEADERS,
                        stored.getSecretsCiphertext(),
                        stored.getSecretsNonce(),
                        stored.getSecretsKeyVersion());
        assertEquals(
                Map.of("Authorization", "Bearer top-secret", "X-Api-Key", "new-key"),
                afterPatchDecrypted);
    }

    @Test
    void rediscoverAlignsToolsIncrementallyPreservingIdAndApprovalMetadata() {
        McpServerEntity server = new McpServerEntity();
        server.setId("mcp_00000000000000000000000000000001");
        server.setName("HR MCP");
        server.setTransport(McpTransport.STDIO);
        server.setConfig(new StdioConfig("/usr/bin/python3", List.of("srv.py"), null));
        SecretCipher.SealedSecrets sealed =
                secretCipher.seal(
                        server.getId(),
                        SecretPurpose.STDIO_ENVIRONMENT,
                        Map.of("HR_TOKEN", "sec-1"));
        server.setSecretsCiphertext(sealed.ciphertext());
        server.setSecretsNonce(sealed.nonce());
        server.setSecretsKeyVersion(sealed.keyVersion());
        server.setConfigVersion(3);
        server.setEnabled(true);
        server.setVisibilityScope(VisibilityScope.COMPANY);

        McpToolEntity survivingTool = new McpToolEntity();
        survivingTool.setId("tool_11111111111111111111111111111111");
        survivingTool.setServerId(server.getId());
        survivingTool.setRemoteName("approve_leave");
        survivingTool.setFunctionName("mcp__11111111111111111111111111111111");
        survivingTool.setDescription("旧描述");
        survivingTool.setInputSchema(Map.of("type", "object"));
        survivingTool.setRequiresApproval(true);
        survivingTool.setDisplayName("审批请假");
        survivingTool.setApprovalSummaryTemplate("批准 {employee} 的请假申请");
        survivingTool.setParameterLabels(Map.of("employee", "员工"));
        survivingTool.setResultLabels(Map.of("ticket_id", "工单号"));

        McpToolEntity removedTool = new McpToolEntity();
        removedTool.setId("tool_22222222222222222222222222222222");
        removedTool.setServerId(server.getId());
        removedTool.setRemoteName("legacy_tool");
        removedTool.setFunctionName("mcp__22222222222222222222222222222222");

        when(serverMapper.selectOne(any())).thenReturn(server);
        when(serverMapper.selectActiveByIdForUpdate(server.getId())).thenReturn(server);
        when(toolMapper.selectList(any())).thenReturn(List.of(survivingTool, removedTool));
        when(accessPolicyService.listGrants(ResourceType.MCP_SERVER, server.getId()))
                .thenReturn(List.of());
        when(transportClient.discover(any(), any()))
                .thenReturn(
                        List.of(
                                new DiscoveredMcpTool(
                                        "approve_leave",
                                        "新描述：审批员工请假",
                                        Map.of("type", "object", "required", List.of("employee"))),
                                new DiscoveredMcpTool(
                                        "list_holidays", "查询节假日", Map.of("type", "object"))));

        McpServerResponse response = service.rediscoverMcp(adminCtx(), server.getId());
        assertEquals(4, response.configVersion());

        // 下线工具被删除
        verify(toolMapper).deleteById("tool_22222222222222222222222222222222");

        // 存活工具无损保留 ID、function_name 与审批配置，仅更新 description 与 schema
        ArgumentCaptor<McpToolEntity> updatedCaptor = ArgumentCaptor.forClass(McpToolEntity.class);
        verify(toolMapper).updateById(updatedCaptor.capture());
        McpToolEntity updated = updatedCaptor.getValue();
        assertEquals("tool_11111111111111111111111111111111", updated.getId());
        assertEquals("mcp__11111111111111111111111111111111", updated.getFunctionName());
        assertTrue(updated.getRequiresApproval());
        assertEquals("审批请假", updated.getDisplayName());
        assertEquals("批准 {employee} 的请假申请", updated.getApprovalSummaryTemplate());
        assertEquals(Map.of("employee", "员工"), updated.getParameterLabels());
        assertEquals(Map.of("ticket_id", "工单号"), updated.getResultLabels());
        assertEquals("新描述：审批员工请假", updated.getDescription());

        // 新增工具插入新行
        ArgumentCaptor<McpToolEntity> insertedCaptor = ArgumentCaptor.forClass(McpToolEntity.class);
        verify(toolMapper, times(1)).insert(insertedCaptor.capture());
        assertEquals("list_holidays", insertedCaptor.getValue().getRemoteName());
        assertFalse(insertedCaptor.getValue().getRequiresApproval());
    }

    @Test
    void unregisterClearsSecretsAndAllowsNameReuseWhileActiveConflictThrows409() {
        McpServerEntity active = new McpServerEntity();
        active.setId("mcp_01");
        active.setName("SharedName");
        active.setTransport(McpTransport.STREAMABLE_HTTP);
        active.setConfig(new StreamableHttpConfig("https://mcp.example.com/rpc"));
        active.setSecretsCiphertext(new byte[] {1, 2});
        active.setSecretsNonce(new byte[12]);
        active.setSecretsKeyVersion(1);
        active.setConfigVersion(1);
        active.setEnabled(true);
        active.setVisibilityScope(VisibilityScope.COMPANY);

        when(serverMapper.selectActiveByIdForUpdate("mcp_01")).thenReturn(active);
        service.unregisterMcp(adminCtx(), "mcp_01");

        assertNotNull(active.getDeletedAt());
        assertFalse(active.getEnabled());
        assertNull(active.getSecretsCiphertext());
        assertNull(active.getSecretsNonce());
        assertNull(active.getSecretsKeyVersion());
        verify(accessPolicyService).deleteResourceGrants(ResourceType.MCP_SERVER, "mcp_01");
        verify(toolMapper).delete(any());

        // 唯一约束冲突映射为 409 mcp_server_name_conflict
        when(accessPolicyService.resolveAndValidateVisibility(
                        anyString(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean()))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, List.of()));
        when(transportClient.discover(any(), any())).thenReturn(List.of());
        when(serverMapper.insert(any(McpServerEntity.class)))
                .thenThrow(
                        new DataIntegrityViolationException(
                                "duplicate key value violates unique constraint \"uq_mcp_servers_name_active\""));

        DomainException conflict =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.registerMcp(
                                        adminCtx(),
                                        new McpServerCreateRequest(
                                                "SharedName",
                                                McpTransport.STREAMABLE_HTTP,
                                                "https://mcp.example.com/rpc",
                                                null,
                                                null,
                                                null,
                                                Map.of(),
                                                VisibilityScope.COMPANY,
                                                null,
                                                null)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("mcp_server_name_conflict", conflict.getCode());
    }

    @Test
    void nonAdminRejectedWith403() {
        AuthContext memberCtx =
                new AuthContext(
                        new AuthUser(
                                "usr_m",
                                "m@corp.com",
                                "Member",
                                UserStatus.ACTIVE,
                                UserRole.MEMBER,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                now,
                                now),
                        "ses_m");
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> service.listMcpServers(memberCtx, 1, 20));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        assertEquals("mcp_admin_required", ex.getCode());
    }

    @Test
    void nullableColumnsClearedViaUpdateByIdUseAlwaysStrategy() throws Exception {
        for (String fieldName :
                List.of("ownerDepartmentId", "secretsCiphertext", "secretsNonce", "secretsKeyVersion")) {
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
    void patchVisibilityToCompanyAndRemovingLastSecretClearsNullableFields() throws Exception {
        McpServerEntity stored = new McpServerEntity();
        stored.setId("mcp_dept_1");
        stored.setName("DeptOps");
        stored.setTransport(McpTransport.STDIO);
        stored.setConfig(
                new StdioConfig("/usr/bin/python3", List.of("/app/mcp_servers/demo.py"), null));
        SecretCipher.SealedSecrets sealed =
                secretCipher.seal(
                        stored.getId(), SecretPurpose.STDIO_ENVIRONMENT, Map.of("TOKEN", "abc"));
        stored.setSecretsCiphertext(sealed.ciphertext());
        stored.setSecretsNonce(sealed.nonce());
        stored.setSecretsKeyVersion(sealed.keyVersion());
        stored.setConfigVersion(1);
        stored.setEnabled(true);
        stored.setVisibilityScope(VisibilityScope.DEPARTMENT);
        stored.setOwnerDepartmentId("dept_hr");

        when(serverMapper.selectOne(any())).thenReturn(stored);
        when(serverMapper.selectActiveByIdForUpdate(stored.getId())).thenReturn(stored);
        when(accessPolicyService.resolveAndValidateVisibility(
                        anyString(),
                        eq(ResourceType.MCP_SERVER),
                        eq(VisibilityScope.COMPANY),
                        eq(null),
                        eq(null),
                        eq(false),
                        any(),
                        eq(true)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, List.of()));
        when(accessPolicyService.replaceResourceGrants(ResourceType.MCP_SERVER, stored.getId(), List.of()))
                .thenReturn(List.of());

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
        McpServerResponse patched = service.patchMcp(adminCtx(), stored.getId(), patch);

        assertEquals(2, patched.configVersion());
        assertEquals(VisibilityScope.COMPANY, patched.visibilityScope());
        assertNull(patched.ownerDepartmentId());
        assertTrue(patched.secrets().isEmpty());
        assertNull(stored.getOwnerDepartmentId());
        assertNull(stored.getSecretsCiphertext());
        assertNull(stored.getSecretsNonce());
        assertNull(stored.getSecretsKeyVersion());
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

        StdioConfig stdioNoCwd = new StdioConfig("/usr/bin/python3", List.of("srv.py", "--stdio"), null);
        String stdioJson = jsonbMapper.writeValueAsString(stdioNoCwd);
        JsonNode stdioNode = jsonbMapper.readTree(stdioJson);
        assertEquals("/usr/bin/python3", stdioNode.get("command").asText());
        assertEquals(2, stdioNode.get("args").size());
        assertFalse(stdioNode.has("cwd"));
        assertFalse(stdioNode.has("transport"));
        assertEquals(stdioNoCwd, jsonbMapper.readValue(stdioJson, McpServerConfig.class));

        // 兼容历史带显式 "cwd": null 和未知字段的 JSONB
        String legacyStdioJson = "{\"command\":\"/usr/bin/python3\",\"args\":[\"srv.py\"],\"cwd\":null,\"legacy_extra\":1}";
        assertEquals(
                new StdioConfig("/usr/bin/python3", List.of("srv.py"), null),
                jsonbMapper.readValue(legacyStdioJson, McpServerConfig.class));

        // 非法配置在反序列化阶段报错
        assertThrows(
                JsonMappingException.class,
                () -> jsonbMapper.readValue("{}", McpServerConfig.class));
        assertThrows(
                JsonMappingException.class,
                () -> jsonbMapper.readValue("{\"url\":\"https://a.example.com\",\"command\":\"/usr/bin/python3\"}", McpServerConfig.class));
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
    void mcpServerConfigTypeHandlerWritesJsonbPgObjectAndReadsBack() throws Exception {
        McpServerConfigTypeHandler handler = new McpServerConfigTypeHandler();

        // 1. StreamableHttpConfig 写入与读回往返
        PreparedStatement httpPs = mock(PreparedStatement.class);
        StreamableHttpConfig httpConfig = new StreamableHttpConfig("https://mcp.example.com/rpc");
        handler.setNonNullParameter(httpPs, 1, httpConfig, JdbcType.OTHER);
        ArgumentCaptor<Object> httpCaptor = ArgumentCaptor.forClass(Object.class);
        verify(httpPs).setObject(eq(1), httpCaptor.capture());

        assertTrue(httpCaptor.getValue() instanceof PGobject);
        PGobject httpPgObject = (PGobject) httpCaptor.getValue();
        assertEquals("jsonb", httpPgObject.getType());
        JsonNode httpWritten = MAPPER.readTree(httpPgObject.getValue());
        assertEquals("https://mcp.example.com/rpc", httpWritten.get("url").asText());

        ResultSet httpRs = mock(ResultSet.class);
        when(httpRs.getString("config")).thenReturn(httpPgObject.getValue());
        assertEquals(httpConfig, handler.getNullableResult(httpRs, "config"));

        // 2. StdioConfig 写入与读回往返
        PreparedStatement stdioPs = mock(PreparedStatement.class);
        StdioConfig stdioConfig =
                new StdioConfig("/usr/bin/python3", List.of("srv.py"), "/app/mcp");
        handler.setNonNullParameter(stdioPs, 1, stdioConfig, JdbcType.OTHER);
        ArgumentCaptor<Object> stdioCaptor = ArgumentCaptor.forClass(Object.class);
        verify(stdioPs).setObject(eq(1), stdioCaptor.capture());

        assertTrue(stdioCaptor.getValue() instanceof PGobject);
        PGobject stdioPgObject = (PGobject) stdioCaptor.getValue();
        assertEquals("jsonb", stdioPgObject.getType());
        JsonNode stdioWritten = MAPPER.readTree(stdioPgObject.getValue());
        assertEquals("/usr/bin/python3", stdioWritten.get("command").asText());
        assertEquals("srv.py", stdioWritten.get("args").get(0).asText());
        assertEquals("/app/mcp", stdioWritten.get("cwd").asText());

        ResultSet stdioRs = mock(ResultSet.class);
        when(stdioRs.getString("config")).thenReturn(stdioPgObject.getValue());
        assertEquals(stdioConfig, handler.getNullableResult(stdioRs, "config"));

        when(stdioRs.getString("config")).thenReturn(null);
        assertNull(handler.getNullableResult(stdioRs, "config"));
    }

    @Test
    void selectActiveByIdForUpdateUsesEntityResultMapWithConfigTypeHandler() throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(McpServerMapper.class);

        MappedStatement selectById = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectById");
        MappedStatement selectForUpdate = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectActiveByIdForUpdate");

        assertFalse(selectForUpdate.getResultMaps().isEmpty());
        ResultMap forUpdateMap = selectForUpdate.getResultMaps().get(0);
        assertEquals(selectById.getResultMaps().get(0).getId(), forUpdateMap.getId());

        ResultMapping configMapping = forUpdateMap.getResultMappings().stream()
                .filter(m -> "config".equals(m.getColumn()) && "config".equals(m.getProperty()))
                .findFirst()
                .orElseThrow();
        assertTrue(configMapping.getTypeHandler() instanceof McpServerConfigTypeHandler);

        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("config")).thenReturn("{\"url\":\"https://mcp.example.com/rpc\"}");
        Object mapped = configMapping.getTypeHandler().getResult(rs, "config");
        assertEquals(new StreamableHttpConfig("https://mcp.example.com/rpc"), mapped);
    }
}
