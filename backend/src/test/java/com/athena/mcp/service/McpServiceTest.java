package com.athena.mcp.service;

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
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.SecretPurpose;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.UserRole;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
        adminUser.setRole("super_admin");
        adminUser.setStatus("active");
        when(userMapper.selectOne(any())).thenReturn(adminUser);
    }

    private AuthContext adminCtx() {
        return new AuthContext(
                new AuthUser(
                        "usr_sa",
                        "sa@corp.com",
                        "SuperAdmin",
                        "active",
                        UserRole.SUPER_ADMIN,
                        "local",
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
                        "streamable_http",
                        "https://mcp.corp.internal/rpc",
                        null,
                        null,
                        null,
                        Map.of("Authorization", "Bearer top-secret", "X-Tenant", "t1"),
                        "company",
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
                        stored.getKeyVersion());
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
                        stored.getKeyVersion());
        assertEquals(
                Map.of("Authorization", "Bearer top-secret", "X-Api-Key", "new-key"),
                afterPatchDecrypted);
    }

    @Test
    void rediscoverAlignsToolsIncrementallyPreservingIdAndApprovalMetadata() {
        McpServerEntity server = new McpServerEntity();
        server.setId("mcp_00000000000000000000000000000001");
        server.setName("HR MCP");
        server.setTransport("stdio");
        server.setConfigJson(Map.of("command", "/usr/bin/python3", "args", List.of("srv.py")));
        SecretCipher.SealedSecrets sealed =
                secretCipher.seal(
                        server.getId(),
                        SecretPurpose.STDIO_ENVIRONMENT,
                        Map.of("HR_TOKEN", "sec-1"));
        server.setSecretsCiphertext(sealed.ciphertext());
        server.setSecretsNonce(sealed.nonce());
        server.setKeyVersion(sealed.keyVersion());
        server.setConfigVersion(3);
        server.setEnabled(true);
        server.setVisibilityScope("company");

        McpToolEntity survivingTool = new McpToolEntity();
        survivingTool.setId("tool_11111111111111111111111111111111");
        survivingTool.setServerId(server.getId());
        survivingTool.setRemoteName("approve_leave");
        survivingTool.setModelName("mcp__11111111111111111111111111111111");
        survivingTool.setDescription("旧描述");
        survivingTool.setInputSchemaJson(Map.of("type", "object"));
        survivingTool.setRequiresApproval(true);
        survivingTool.setDisplayName("审批请假");
        survivingTool.setApprovalSummaryTemplate("批准 {employee} 的请假申请");
        survivingTool.setParameterLabelsJson(Map.of("employee", "员工"));
        survivingTool.setResultLabelsJson(Map.of("ticket_id", "工单号"));

        McpToolEntity removedTool = new McpToolEntity();
        removedTool.setId("tool_22222222222222222222222222222222");
        removedTool.setServerId(server.getId());
        removedTool.setRemoteName("legacy_tool");
        removedTool.setModelName("mcp__22222222222222222222222222222222");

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

        // 存活工具无损保留 ID、model_name 与审批配置，仅更新 description 与 schema
        ArgumentCaptor<McpToolEntity> updatedCaptor = ArgumentCaptor.forClass(McpToolEntity.class);
        verify(toolMapper).updateById(updatedCaptor.capture());
        McpToolEntity updated = updatedCaptor.getValue();
        assertEquals("tool_11111111111111111111111111111111", updated.getId());
        assertEquals("mcp__11111111111111111111111111111111", updated.getModelName());
        assertTrue(updated.getRequiresApproval());
        assertEquals("审批请假", updated.getDisplayName());
        assertEquals("批准 {employee} 的请假申请", updated.getApprovalSummaryTemplate());
        assertEquals(Map.of("employee", "员工"), updated.getParameterLabelsJson());
        assertEquals(Map.of("ticket_id", "工单号"), updated.getResultLabelsJson());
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
        active.setTransport("streamable_http");
        active.setConfigJson(Map.of("url", "https://mcp.example.com/rpc"));
        active.setSecretsCiphertext(new byte[] {1, 2});
        active.setSecretsNonce(new byte[12]);
        active.setKeyVersion(1);
        active.setConfigVersion(1);
        active.setEnabled(true);
        active.setVisibilityScope("company");

        when(serverMapper.selectActiveByIdForUpdate("mcp_01")).thenReturn(active);
        service.unregisterMcp(adminCtx(), "mcp_01");

        assertNotNull(active.getDeletedAt());
        assertFalse(active.getEnabled());
        assertNull(active.getSecretsCiphertext());
        assertNull(active.getSecretsNonce());
        assertNull(active.getKeyVersion());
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
                                                "streamable_http",
                                                "https://mcp.example.com/rpc",
                                                null,
                                                null,
                                                null,
                                                Map.of(),
                                                "company",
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
                                "active",
                                UserRole.MEMBER,
                                "local",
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
                List.of("ownerDepartmentId", "secretsCiphertext", "secretsNonce", "keyVersion")) {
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
        stored.setTransport("stdio");
        stored.setConfigJson(
                Map.of("command", "/usr/bin/python3", "args", List.of("/app/mcp_servers/demo.py")));
        SecretCipher.SealedSecrets sealed =
                secretCipher.seal(
                        stored.getId(), SecretPurpose.STDIO_ENVIRONMENT, Map.of("TOKEN", "abc"));
        stored.setSecretsCiphertext(sealed.ciphertext());
        stored.setSecretsNonce(sealed.nonce());
        stored.setKeyVersion(sealed.keyVersion());
        stored.setConfigVersion(1);
        stored.setEnabled(true);
        stored.setVisibilityScope("department");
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
        assertEquals("company", patched.visibilityScope());
        assertNull(patched.ownerDepartmentId());
        assertTrue(patched.secrets().isEmpty());
        assertNull(stored.getOwnerDepartmentId());
        assertNull(stored.getSecretsCiphertext());
        assertNull(stored.getSecretsNonce());
        assertNull(stored.getKeyVersion());
    }
}
