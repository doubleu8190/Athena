package com.athena.systemprompt.service;

import com.athena.auth.service.SuperAdminSessionVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.systemprompt.SystemPromptPostgresTestSupport;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptRestoreRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptSaveRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionListResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionResponse;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;

class SystemPromptServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void requireSuperAdmin_rejectsNullOrNonAdminActorOffline() {
        SystemPromptService service =
                new SystemPromptService(
                        null,
                        null,
                        new SuperAdminSessionVerifier(null, null, Clock.fixed(NOW, ZoneOffset.UTC)),
                        Clock.fixed(NOW, ZoneOffset.UTC));
        AuthContext member = new AuthContext(
                new AuthUser(
                        "u1",
                        "m@b.com",
                        "M",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        NOW,
                        NOW),
                "s1");

        assertThatThrownBy(() -> service.getCurrent(null, "main"))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> service.getCurrent(member, "main"))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void requireSuperAdmin_rejectsMissingRevokedExpiredSessionAndDemotedUser() throws Exception {
        SystemPromptPostgresTestSupport.withIsolatedSchema(
                "sysprompt_auth",
                NOW,
                ctx -> {
                    SystemPromptService service = ctx.service();
                    AuthContext admin = SystemPromptPostgresTestSupport.seedSuperAdmin(
                            ctx, "u_admin", "ses_1", NOW);

                    AuthContext missingSession = new AuthContext(admin.user(), "ses_missing");
                    assertThatThrownBy(() -> service.getCurrent(missingSession, "main"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    ctx.jdbc().update(
                            "UPDATE auth_sessions SET revoked_at = ? WHERE id = ?",
                            Timestamp.from(NOW),
                            "ses_1");
                    assertThatThrownBy(() -> service.getCurrent(admin, "main"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    ctx.jdbc().update(
                            "UPDATE auth_sessions SET revoked_at = NULL, expires_at = ? WHERE id = ?",
                            Timestamp.from(NOW.minus(Duration.ofSeconds(1))),
                            "ses_1");
                    assertThatThrownBy(() -> service.getCurrent(admin, "main"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    ctx.jdbc().update(
                            "UPDATE auth_sessions SET expires_at = ? WHERE id = ?",
                            Timestamp.from(NOW.plus(Duration.ofHours(1))),
                            "ses_1");
                    ctx.jdbc().update(
                            "UPDATE users SET role = 'member' WHERE id = ?",
                            "u_admin");
                    assertThatThrownBy(() -> service.getCurrent(admin, "main"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");
                });
    }

    @Test
    void getCurrentListAndGetVersion_coverSuccessPaginationAndErrors() throws Exception {
        SystemPromptPostgresTestSupport.withIsolatedSchema(
                "sysprompt_read",
                NOW,
                ctx -> {
                    Timestamp initialTs = ctx.jdbc().queryForObject(
                            "SELECT created_at FROM system_prompt_versions"
                                    + " WHERE id = 'sysprompt_main_initial'",
                            Timestamp.class);
                    Instant initialCreatedAt = Objects.requireNonNull(initialTs).toInstant();
                    ctx.clock().setInstant(initialCreatedAt.plusSeconds(1));

                    SystemPromptService service = ctx.service();
                    AuthContext admin = SystemPromptPostgresTestSupport.seedSuperAdmin(
                            ctx, "u_admin", "ses_1", initialCreatedAt);

                    assertThatThrownBy(() -> service.getCurrent(admin, "bad_kind"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_invalid");

                    SystemPromptVersionResponse initial = service.getCurrent(admin, "main");
                    assertThat(initial.id()).isEqualTo("sysprompt_main_v5");
                    assertThat(initial.kind()).isEqualTo(SystemPromptKind.MAIN);
                    assertThat(initial.content()).isNotBlank();
                    assertThat(initial.content())
                            .contains("dispatch_subagents")
                            .contains("需要人工审批的工具")
                            .contains("request_user_input")
                            .contains("无需人工审批")
                            .contains("【职责边界】")
                            .contains("【事实依据与反幻觉】")
                            .contains("超出系统职责范围")
                            .contains("严禁编造");

                    ctx.clock().setInstant(initialCreatedAt.plusSeconds(10));
                    SystemPromptVersionResponse v2 = service.save(
                            admin,
                            "main",
                            new SystemPromptSaveRequest("Prompt v2", initial.id()));
                    assertThat(v2).isNotNull();

                    assertThatThrownBy(() -> service.listVersions(admin, "main", 0, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_page_invalid");
                    assertThatThrownBy(() -> service.listVersions(admin, "main", 1, 101))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_page_invalid");

                    SystemPromptVersionListResponse page1 = service.listVersions(admin, "main", 1, 1);
                    assertThat(page1.total()).isEqualTo(6L);
                    assertThat(page1.items()).hasSize(1);
                    assertThat(page1.items().get(0).id()).isEqualTo(v2.id());

                    SystemPromptVersionListResponse page2 = service.listVersions(admin, "main", 2, 1);
                    assertThat(page2.total()).isEqualTo(6L);
                    assertThat(page2.items()).hasSize(1);
                    assertThat(page2.items().get(0).id()).isEqualTo(initial.id());

                    SystemPromptVersionListResponse page3 = service.listVersions(admin, "main", 3, 1);
                    assertThat(page3.items()).hasSize(1);
                    assertThat(page3.items().get(0).id()).isEqualTo("sysprompt_main_v4");

                    assertThatThrownBy(() -> service.getVersion(admin, "main", ""))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_version_invalid");
                    assertThatThrownBy(() -> service.getVersion(admin, "main", "sysp_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_not_found");
                    assertThatThrownBy(
                                    () -> service.getCurrent(admin, "compression"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_invalid");
                    assertThat(service.getVersion(admin, "main", v2.id()).content())
                            .isEqualTo("Prompt v2");

                    ctx.jdbc().update("DELETE FROM system_prompt_settings WHERE kind = 'main'");
                    assertThatThrownBy(() -> service.getCurrent(admin, "main"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_unavailable")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                });
    }

    @Test
    void saveAndRestore_enforceCasNoOpAndSwitchPointer() throws Exception {
        SystemPromptPostgresTestSupport.withIsolatedSchema(
                "sysprompt_write",
                NOW,
                ctx -> {
                    SystemPromptService service = ctx.service();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();
                    AuthContext admin = SystemPromptPostgresTestSupport.seedSuperAdmin(
                            ctx, "u_admin", "ses_1", NOW);
                    SystemPromptVersionResponse initial = service.getCurrent(admin, "main");

                    assertThatThrownBy(
                                    () -> service.save(
                                            admin,
                                            "main",
                                            new SystemPromptSaveRequest("   ", initial.id())))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_invalid");

                    assertThatThrownBy(
                                    () -> service.save(
                                            admin,
                                            "main",
                                            new SystemPromptSaveRequest("New", "sysp_stale")))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_version_conflict")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);

                    SystemPromptVersionResponse noOp = service.save(
                            admin,
                            "main",
                            new SystemPromptSaveRequest(initial.content(), initial.id()));
                    assertThat(noOp).isNotNull();
                    assertThat(noOp.id()).isEqualTo(initial.id());
                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM system_prompt_versions"
                                                    + " WHERE kind = 'main'",
                                            Integer.class))
                            .isEqualTo(5);

                    SystemPromptVersionResponse saved = service.save(
                            admin,
                            "main",
                            new SystemPromptSaveRequest("New prompt", initial.id()));
                    assertThat(saved).isNotNull();
                    assertThat(saved.content()).isEqualTo("New prompt");
                    assertThat(saved.id()).isNotEqualTo(initial.id());
                    assertThat(service.getCurrent(admin, "main").id()).isEqualTo(saved.id());

                    assertThatThrownBy(
                                    () -> service.restore(
                                            admin,
                                            "main",
                                            new SystemPromptRestoreRequest(
                                                    initial.id(), "sysp_stale")))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_version_conflict");

                    assertThatThrownBy(
                                    () -> service.restore(
                                            admin,
                                            "main",
                                            new SystemPromptRestoreRequest(
                                                    "sysp_missing", saved.id())))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("system_prompt_not_found");

                    SystemPromptVersionResponse restored = service.restore(
                            admin,
                            "main",
                            new SystemPromptRestoreRequest(initial.id(), saved.id()));
                    assertThat(restored).isNotNull();
                    assertThat(restored.content()).isEqualTo(initial.content());
                    assertThat(restored.restoredFromVersionId()).isEqualTo(initial.id());
                    assertThat(service.getCurrent(admin, "main").id()).isEqualTo(restored.id());
                });
    }

    @Test
    void saveAndRestore_rollbackInsertedVersionWhenPointerSwitchFails() throws Exception {
        SystemPromptPostgresTestSupport.withIsolatedSchema(
                "sysprompt_tx_rb",
                NOW,
                ctx -> {
                    SystemPromptService service = ctx.service();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();
                    AuthContext admin = SystemPromptPostgresTestSupport.seedSuperAdmin(
                            ctx, "u_admin", "ses_1", NOW);
                    SystemPromptVersionResponse initial = service.getCurrent(admin, "main");

                    ctx.jdbc().execute(
                            "CREATE OR REPLACE FUNCTION fail_setting_pointer_update()"
                                    + " RETURNS trigger AS $$"
                                    + " BEGIN"
                                    + "   RAISE EXCEPTION 'simulated_setting_update_failure';"
                                    + " END;"
                                    + " $$ LANGUAGE plpgsql");
                    ctx.jdbc().execute(
                            "CREATE TRIGGER trg_fail_setting_pointer_update"
                                    + " BEFORE UPDATE ON system_prompt_settings"
                                    + " FOR EACH ROW EXECUTE FUNCTION fail_setting_pointer_update()");

                    assertThatThrownBy(
                                    () -> service.save(
                                            admin,
                                            "main",
                                            new SystemPromptSaveRequest(
                                                    "Should roll back", initial.id())))
                            .isInstanceOf(DataAccessException.class)
                            .hasMessageContaining("simulated_setting_update_failure");

                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM system_prompt_versions"
                                                    + " WHERE kind = 'main'",
                                            Integer.class))
                            .isEqualTo(5);
                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT current_version_id FROM system_prompt_settings"
                                                    + " WHERE kind = 'main'",
                                            String.class))
                            .isEqualTo(initial.id());

                    assertThatThrownBy(
                                    () -> service.restore(
                                            admin,
                                            "main",
                                            new SystemPromptRestoreRequest(
                                                    initial.id(), initial.id())))
                            .isInstanceOf(DataAccessException.class)
                            .hasMessageContaining("simulated_setting_update_failure");

                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT COUNT(*) FROM system_prompt_versions"
                                                    + " WHERE kind = 'main'",
                                            Integer.class))
                            .isEqualTo(5);
                    assertThat(
                                    ctx.jdbc().queryForObject(
                                            "SELECT current_version_id FROM system_prompt_settings"
                                                    + " WHERE kind = 'main'",
                                            String.class))
                            .isEqualTo(initial.id());
                });
    }
}
