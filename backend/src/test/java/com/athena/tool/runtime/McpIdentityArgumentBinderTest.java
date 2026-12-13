package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.config.JacksonConfig;
import com.athena.security.enums.UserRole;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.runtime.McpIdentityArgumentBinder.BindResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpIdentityArgumentBinderTest {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    @Test
    void projectSchemaForModelRemovesBoundParamsWithoutMutatingOriginalSchema() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_id_proj",
                ctx -> {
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

                    Map<String, Object> projected =
                            ctx.identityBinder().projectSchemaForModel(originalSchema);

                    Map<?, ?> projectedProps = (Map<?, ?>) projected.get("properties");
                    List<?> projectedReq = (List<?>) projected.get("required");

                    assertTrue(projectedProps.containsKey("employee_no"));
                    assertFalse(projectedProps.containsKey("operator_no"));
                    assertFalse(projectedProps.containsKey("auditor_no"));
                    assertEquals(List.of("employee_no"), projectedReq);

                    assertTrue(
                            ((Map<?, ?>) originalSchema.get("properties"))
                                    .containsKey("operator_no"));
                    assertEquals(3, ((List<?>) originalSchema.get("required")).size());
                });
    }

    @Test
    void bindArgumentsInjectsMissingOperatorNoAndOverridesSpoofedValuePreservingTargetEmployeeNo()
            throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_id_bind",
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_1",
                            "ses_1",
                            UserRole.MEMBER,
                            "MOCK006",
                            ctx.clock().instant());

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

                    BindResult missingResult =
                            ctx.identityBinder()
                                    .bindArgumentsJson(
                                            "run_1",
                                            "usr_1",
                                            "tool_1",
                                            schema,
                                            "{\"employee_no\":\"XC1001\"}");
                    assertTrue(missingResult.ok());
                    Map<String, Object> missingMap =
                            JSON_MAPPER.readValue(
                                    missingResult.effectiveArgumentsJson(),
                                    new TypeReference<>() {});
                    assertEquals("XC1001", missingMap.get("employee_no"));
                    assertEquals("MOCK006", missingMap.get("operator_no"));

                    BindResult spoofedResult =
                            ctx.identityBinder()
                                    .bindArgumentsJson(
                                            "run_1",
                                            "usr_1",
                                            "tool_1",
                                            schema,
                                            "{\"employee_no\":\"XC1001\",\"operator_no\":\"ADMIN001\"}");
                    assertTrue(spoofedResult.ok());
                    Map<String, Object> spoofedMap =
                            JSON_MAPPER.readValue(
                                    spoofedResult.effectiveArgumentsJson(),
                                    new TypeReference<>() {});
                    assertEquals("XC1001", spoofedMap.get("employee_no"));
                    assertEquals("MOCK006", spoofedMap.get("operator_no"));
                });
    }

    @Test
    void bindArgumentsRejectsSpoofedOperatorNoWhenPolicyIsReject() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_id_reject",
                sec -> sec.setIdentitySpoofingPolicy(IdentitySpoofingPolicy.REJECT),
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_1",
                            "ses_1",
                            UserRole.MEMBER,
                            "MOCK006",
                            ctx.clock().instant());

                    Map<String, Object> schema =
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("operator_no", Map.of("type", "string")),
                                    "required",
                                    List.of("operator_no"));

                    BindResult result =
                            ctx.identityBinder()
                                    .bindArgumentsJson(
                                            "run_1",
                                            "usr_1",
                                            "tool_1",
                                            schema,
                                            "{\"operator_no\":\"ADMIN001\"}");

                    assertFalse(result.ok());
                    assertEquals("mcp_identity_spoofing_rejected", result.errorCode());
                });
    }

    @Test
    void bindArgumentsFailsWhenRequiredOperatorNoAndUserHasNoEmployeeNo() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_id_noemp",
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_no_emp",
                            "ses_no_emp",
                            UserRole.MEMBER,
                            "   ",
                            ctx.clock().instant());

                    Map<String, Object> schema =
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("operator_no", Map.of("type", "string")),
                                    "required",
                                    List.of("operator_no"));

                    BindResult result =
                            ctx.identityBinder()
                                    .bindArgumentsJson(
                                            "run_1",
                                            "usr_no_emp",
                                            "tool_1",
                                            schema,
                                            "{\"operator_no\":\"FAKE001\"}");

                    assertFalse(result.ok());
                    assertEquals("user_employee_no_missing", result.errorCode());
                });
    }

    @Test
    void bindArgumentsDoesNotInjectWhenSchemaHasNoBoundParams() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_id_nobound",
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_1",
                            "ses_1",
                            UserRole.MEMBER,
                            "MOCK006",
                            ctx.clock().instant());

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
                            ctx.identityBinder()
                                    .bindArgumentsJson("run_1", "usr_1", "tool_1", schema, rawJson);

                    assertTrue(result.ok());
                    assertEquals(rawJson, result.effectiveArgumentsJson());
                });
    }
}
