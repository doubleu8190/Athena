package com.athena.tool.runtime;


import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.security.enums.UserStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.tool.runtime.McpIdentityArgumentBinder.BindResult;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class McpIdentityArgumentBinderExtendedTest {

    private UserMapper userMapper;
    private AthenaProperties properties;
    private McpIdentityArgumentBinder binder;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        properties = new AthenaProperties();
        properties.getSecurity().setIdentityBoundParams(Map.of(
                "operator_no", "employee_no",
                "uid", "user_id",
                "mail", "email",
                "uname", "display_name"));
        binder = new McpIdentityArgumentBinder(userMapper, properties);
    }

    @Test
    void applyForDisplay_andResolveAllUserAttributes_andOptionalSpoofing() {
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "operator_no", Map.of("type", "string"),
                        "uid", Map.of("type", "string"),
                        "mail", Map.of("type", "string"),
                        "uname", Map.of("type", "string"),
                        "reason", Map.of("type", "string")),
                "required", List.of("reason"));

        UserEntity user = new UserEntity();
        user.setId("usr_1");
        user.setEmail("alice@corp.com");
        user.setDisplayName("Alice");
        user.setEmployeeNo(null); // missing optional employee_no
        user.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectById("usr_1")).thenReturn(user);

        // applyForDisplay populates uid, mail, uname
        Map<String, Object> displayed = binder.applyForDisplay("usr_1", schema, Map.of("reason", "leave"));
        assertThat(displayed).containsEntry("uid", "usr_1")
                .containsEntry("mail", "alice@corp.com")
                .containsEntry("uname", "Alice")
                .containsEntry("reason", "leave");

        // applyForDisplay with null/missing user returns original args
        assertThat(binder.applyForDisplay(null, schema, Map.of("a", 1))).containsEntry("a", 1);
        when(userMapper.selectById("usr_missing")).thenReturn(null);
        assertThat(binder.applyForDisplay("usr_missing", schema, Map.of("a", 1))).containsEntry("a", 1);

        // Optional param spoofed while user attribute is empty: override strips it, reject fails
        BindResult stripped = binder.bindArgumentsJson(
                "run_1", "usr_1", "tool_1", schema, "{\"operator_no\":\"SPOOF\",\"reason\":\"ok\"}");
        assertThat(stripped.ok()).isTrue();
        assertThat(stripped.effectiveArgumentsJson()).doesNotContain("SPOOF");

        properties.getSecurity().setIdentitySpoofingPolicy(IdentitySpoofingPolicy.REJECT);
        BindResult rejected = binder.bindArgumentsJson(
                "run_1", "usr_1", "tool_1", schema, "{\"operator_no\":\"SPOOF\",\"reason\":\"ok\"}");
        assertThat(rejected.ok()).isFalse();
        assertThat(rejected.errorCode()).isEqualTo("mcp_identity_spoofing_rejected");

        // Invalid JSON passes through to downstream validator
        BindResult invalidJson = binder.bindArgumentsJson("run_1", "usr_1", "tool_1", schema, "{broken");
        assertThat(invalidJson.ok()).isTrue();

        // Inactive user returns user_not_found
        user.setStatus(UserStatus.DISABLED);
        BindResult disabledRes = binder.bindArgumentsJson("run_1", "usr_1", "tool_1", schema, "{}");
        assertThat(disabledRes.ok()).isFalse();
        assertThat(disabledRes.errorCode()).isEqualTo("user_not_found");
    }
}
