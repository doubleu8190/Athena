package com.athena.tool.runtime;


import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.security.enums.UserStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.tool.runtime.McpIdentityArgumentBinder.BindResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class McpIdentityArgumentBinderTest {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private UserMapper userMapper;
    private AthenaProperties properties;
    private McpIdentityArgumentBinder binder;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        properties = new AthenaProperties();
        binder = new McpIdentityArgumentBinder(userMapper, properties);

        UserEntity user = new UserEntity();
        user.setId("usr_1");
        user.setEmployeeNo("MOCK006");
        user.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectById("usr_1")).thenReturn(user);
    }

    @Test
    void projectSchemaForModelRemovesBoundParamsWithoutMutatingOriginalSchema() {
        Map<String, Object> originalSchema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "employee_no",
                                Map.of("type", "string"),
                                "operator_no",
                                Map.of("type", "string"),
                                "auditor_no",
                                Map.of("type", "string")),
                        "required",
                        List.of("employee_no", "operator_no", "auditor_no"));

        Map<String, Object> projected = binder.projectSchemaForModel(originalSchema);

        Map<?, ?> projectedProps = (Map<?, ?>) projected.get("properties");
        List<?> projectedReq = (List<?>) projected.get("required");

        assertTrue(projectedProps.containsKey("employee_no"));
        assertFalse(projectedProps.containsKey("operator_no"));
        assertFalse(projectedProps.containsKey("auditor_no"));
        assertEquals(List.of("employee_no"), projectedReq);

        // 原始 Schema 不得被修改
        assertTrue(((Map<?, ?>) originalSchema.get("properties")).containsKey("operator_no"));
        assertEquals(3, ((List<?>) originalSchema.get("required")).size());
    }

    @Test
    void bindArgumentsInjectsMissingOperatorNoAndOverridesSpoofedValuePreservingTargetEmployeeNo()
            throws Exception {
        Map<String, Object> schema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "employee_no",
                                Map.of("type", "string"),
                                "operator_no",
                                Map.of("type", "string")),
                        "required",
                        List.of("employee_no", "operator_no"));

        // 模型未传 operator_no
        BindResult missingResult =
                binder.bindArgumentsJson(
                        "run_1",
                        "usr_1",
                        "tool_1",
                        schema,
                        "{\"employee_no\":\"XC1001\"}");
        assertTrue(missingResult.ok());
        Map<String, Object> missingMap =
                JSON_MAPPER.readValue(
                        missingResult.effectiveArgumentsJson(), new TypeReference<>() {});
        assertEquals("XC1001", missingMap.get("employee_no"));
        assertEquals("MOCK006", missingMap.get("operator_no"));

        // 模型伪造了他人 operator_no -> 默认 override 模式强制覆写
        BindResult spoofedResult =
                binder.bindArgumentsJson(
                        "run_1",
                        "usr_1",
                        "tool_1",
                        schema,
                        "{\"employee_no\":\"XC1001\",\"operator_no\":\"ADMIN001\"}");
        assertTrue(spoofedResult.ok());
        Map<String, Object> spoofedMap =
                JSON_MAPPER.readValue(
                        spoofedResult.effectiveArgumentsJson(), new TypeReference<>() {});
        assertEquals("XC1001", spoofedMap.get("employee_no"));
        assertEquals("MOCK006", spoofedMap.get("operator_no"));
    }

    @Test
    void bindArgumentsRejectsSpoofedOperatorNoWhenPolicyIsReject() {
        properties.getSecurity().setIdentitySpoofingPolicy(IdentitySpoofingPolicy.REJECT);
        Map<String, Object> schema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("operator_no", Map.of("type", "string")),
                        "required",
                        List.of("operator_no"));

        BindResult result =
                binder.bindArgumentsJson(
                        "run_1",
                        "usr_1",
                        "tool_1",
                        schema,
                        "{\"operator_no\":\"ADMIN001\"}");

        assertFalse(result.ok());
        assertEquals("mcp_identity_spoofing_rejected", result.errorCode());
    }

    @Test
    void bindArgumentsFailsWhenRequiredOperatorNoAndUserHasNoEmployeeNo() {
        UserEntity userWithoutNo = new UserEntity();
        userWithoutNo.setId("usr_no_emp");
        userWithoutNo.setEmployeeNo("   ");
        userWithoutNo.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectById("usr_no_emp")).thenReturn(userWithoutNo);

        Map<String, Object> schema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("operator_no", Map.of("type", "string")),
                        "required",
                        List.of("operator_no"));

        BindResult result =
                binder.bindArgumentsJson(
                        "run_1",
                        "usr_no_emp",
                        "tool_1",
                        schema,
                        "{\"operator_no\":\"FAKE001\"}");

        assertFalse(result.ok());
        assertEquals("user_employee_no_missing", result.errorCode());
    }

    @Test
    void bindArgumentsDoesNotInjectWhenSchemaHasNoBoundParams() {
        Map<String, Object> schema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("employee_no", Map.of("type", "string")),
                        "required",
                        List.of("employee_no"));

        String rawJson = "{\"employee_no\":\"XC1002\"}";
        BindResult result =
                binder.bindArgumentsJson("run_1", "usr_1", "tool_1", schema, rawJson);

        assertTrue(result.ok());
        assertEquals(rawJson, result.effectiveArgumentsJson());
    }
}
