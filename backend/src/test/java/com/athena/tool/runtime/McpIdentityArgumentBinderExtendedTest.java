package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.config.TestProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.runtime.McpIdentityArgumentBinder.BindResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpIdentityArgumentBinderExtendedTest {

    @Test
    void applyForDisplay_andResolveAllUserAttributes_andOptionalSpoofing() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_id_ext",
                sec ->
                        sec.identityBoundParams(
                                Map.of(
                                        "operator_no", "employee_no",
                                        "uid", "user_id",
                                        "mail", "email",
                                        "uname", "display_name")),
                ctx -> {
                    ToolIntegrationTestSupport.seedUserWithSession(
                            ctx.jdbc(),
                            "usr_1",
                            "ses_1",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            null,
                            ctx.clock().instant());
                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET email = ?, display_name = ? WHERE id = ?",
                                    "alice@corp.com",
                                    "Alice",
                                    "usr_1");

                    Map<String, Object> schema =
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(
                                            "operator_no", Map.of("type", "string"),
                                            "uid", Map.of("type", "string"),
                                            "mail", Map.of("type", "string"),
                                            "uname", Map.of("type", "string"),
                                            "reason", Map.of("type", "string")),
                                    "required",
                                    List.of("reason"));

                    McpIdentityArgumentBinder binder = ctx.identityBinder();

                    // applyForDisplay populates uid, mail, uname
                    Map<String, Object> displayed =
                            binder.applyForDisplay("usr_1", schema, Map.of("reason", "leave"));
                    assertThat(displayed)
                            .containsEntry("uid", "usr_1")
                            .containsEntry("mail", "alice@corp.com")
                            .containsEntry("uname", "Alice")
                            .containsEntry("reason", "leave");

                    // applyForDisplay with null/missing user returns original args
                    assertThat(binder.applyForDisplay(null, schema, Map.of("a", 1)))
                            .containsEntry("a", 1);
                    assertThat(binder.applyForDisplay("usr_missing", schema, Map.of("a", 1)))
                            .containsEntry("a", 1);

                    // Optional param spoofed while user attribute is empty: override strips it, reject fails
                    BindResult stripped =
                            binder.bindArgumentsJson(
                                    "run_1",
                                    "usr_1",
                                    "tool_1",
                                    schema,
                                    "{\"operator_no\":\"SPOOF\",\"reason\":\"ok\"}");
                    assertThat(stripped.ok()).isTrue();
                    assertThat(stripped.effectiveArgumentsJson()).doesNotContain("SPOOF");

                    SecurityProperties rejectSec =
                            TestProperties.security(ctx.securityProperties())
                                    .identitySpoofingPolicy(IdentitySpoofingPolicy.REJECT)
                                    .build();
                    McpIdentityArgumentBinder rejectBinder =
                            new McpIdentityArgumentBinder(ctx.userMapper(), rejectSec);
                    BindResult rejected =
                            rejectBinder.bindArgumentsJson(
                                    "run_1",
                                    "usr_1",
                                    "tool_1",
                                    schema,
                                    "{\"operator_no\":\"SPOOF\",\"reason\":\"ok\"}");
                    assertThat(rejected.ok()).isFalse();
                    assertThat(rejected.errorCode()).isEqualTo("mcp_identity_spoofing_rejected");

                    // Invalid JSON passes through to downstream validator
                    BindResult invalidJson =
                            binder.bindArgumentsJson("run_1", "usr_1", "tool_1", schema, "{broken");
                    assertThat(invalidJson.ok()).isTrue();

                    // Inactive user returns user_not_found
                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET status = ? WHERE id = ?",
                                    UserStatus.DISABLED.value(),
                                    "usr_1");
                    BindResult disabledRes =
                            binder.bindArgumentsJson("run_1", "usr_1", "tool_1", schema, "{}");
                    assertThat(disabledRes.ok()).isFalse();
                    assertThat(disabledRes.errorCode()).isEqualTo("user_not_found");
                });
    }
}
