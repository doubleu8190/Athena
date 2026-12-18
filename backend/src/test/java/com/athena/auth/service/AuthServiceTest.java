package com.athena.auth.service;

import com.athena.config.TestProperties;
import com.athena.config.properties.FeishuProperties;

import static com.athena.auth.AuthPostgresTestSupport.DEFAULT_NOW;
import static com.athena.auth.AuthPostgresTestSupport.seedDepartment;
import static com.athena.auth.AuthPostgresTestSupport.seedDeptAdminScope;
import static com.athena.auth.AuthPostgresTestSupport.seedUser;
import static com.athena.auth.AuthPostgresTestSupport.seedUserDepartment;
import static com.athena.auth.AuthPostgresTestSupport.withIsolatedSchema;
import static com.athena.auth.AuthPostgresTestSupport.withIsolatedSchemaAndFeishu;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.athena.auth.model.AuthModels;
import com.athena.auth.model.AuthModels.AuthProvidersResponse;
import com.athena.auth.model.AuthModels.IssuedAuthResult;
import com.athena.auth.model.AuthModels.MockUserListResponse;
import com.athena.auth.model.AuthModels.UserResponse;
import com.athena.common.TestTransactionTemplates;
import com.athena.config.AthenaProperties;
import com.athena.org.client.FeishuClient;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AuthServiceTest {

    @Test
    void providersAndOfflineInputValidationWorkWithoutDatabase() {
        AthenaProperties props = new AthenaProperties();
        props.setAuthMockEnabled(true);
        FeishuProperties feishuProps = TestProperties.feishu()
                .enabled(true)
                .appId("cli_123")
                .appSecret("sec_123")
                .redirectUri("http://localhost:8000/api/v1/auth/feishu/callback")
                .build();

        Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);
        FeishuClient feishuClient = new FeishuClient(feishuProps, clock);
        OAuthStateStore stateStore = new OAuthStateStore(null, false, Duration.ofSeconds(300), clock);
        LoginRateLimiter rateLimiter = new LoginRateLimiter(null, false, clock);
        AuthService offlineService =
                new AuthService(
                        null,
                        null,
                        null,
                        feishuClient,
                        stateStore,
                        rateLimiter,
                        new Argon2PasswordHasher(),
                        props,
                        TestTransactionTemplates.passthrough(),
                        clock);

        AuthProvidersResponse providers = offlineService.getProviders();
        assertThat(providers.feishuEnabled()).isTrue();
        assertThat(providers.localLoginEnabled()).isTrue();
        assertThat(providers.mockEnabled()).isTrue();

        assertThat(offlineService.authenticate(null)).isNull();
        assertThat(offlineService.authenticate("")).isNull();
        assertThat(offlineService.authenticate("x".repeat(513))).isNull();
        assertThat(offlineService.verifyActiveSessionUser(null, "s1")).isNull();
        assertThat(offlineService.verifyActiveSessionUser("u1", null)).isNull();

        offlineService.logout(null);
        offlineService.logout("");
        offlineService.logout("x".repeat(513));

        // 密码空白或超长在查库前直接拒绝
        assertThatThrownBy(() -> offlineService.login("a@b.com", "", false, "client-1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");
        assertThatThrownBy(() -> offlineService.login("a@b.com", "x".repeat(129), false, "client-1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");

        // 飞书回调缺参校验
        String authorizeUrl = offlineService.buildFeishuAuthorizeUrl("/chat");
        assertThat(authorizeUrl).contains("cli_123").contains("state=");
        assertThatThrownBy(() -> offlineService.handleFeishuCallback(" ", "st_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_oauth_callback");
        assertThatThrownBy(() -> offlineService.handleFeishuCallback("code1", "unknown_state"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_oauth_state");

        // display_name 离线边界校验
        AuthContext ctx =
                new AuthContext(
                        new AuthUser(
                                "u1",
                                "a@b.com",
                                "Alice",
                                UserStatus.ACTIVE,
                                UserRole.MEMBER,
                                AuthProvider.LOCAL,
                                null,
                                "Dev",
                                DEFAULT_NOW,
                                DEFAULT_NOW),
                        "s1");
        assertThatThrownBy(() -> offlineService.updateMe(ctx, "a".repeat(81)))
                .isInstanceOf(DomainException.class)
                .hasMessage("display_name_invalid");
        assertThatThrownBy(() -> offlineService.updateMe(ctx, "Bad\nName"))
                .isInstanceOf(DomainException.class)
                .hasMessage("display_name_invalid");

        // promoteAdmin 空参数与非法邮箱校验
        assertThatThrownBy(() -> offlineService.promoteAdmin("  ", ""))
                .isInstanceOf(DomainException.class)
                .hasMessage("email_or_user_id_required");
        assertThatThrownBy(() -> offlineService.promoteAdmin("bad-email", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_promotion_unavailable");

        // mockLogin 空 ID 校验
        assertThatThrownBy(() -> offlineService.mockLogin("   "))
                .isInstanceOf(DomainException.class)
                .hasMessage("mock_user_not_found");

        // 测试账号选择在 Mock 开关关闭时不可用
        props.setAuthMockEnabled(false);
        assertThatThrownBy(offlineService::listTestAccounts)
                .isInstanceOf(DomainException.class)
                .hasMessage("auth_mock_not_enabled");
        assertThatThrownBy(() -> offlineService.testLogin("u1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("auth_mock_not_enabled");
    }

    @Test
    void loginAuthenticateSlidingExpiryLogoutAndRateLimitPersistInRealPostgres() throws Exception {
        withIsolatedSchema(
                "auth_login_flow",
                props -> {
                    props.setSessionTtlSeconds(3600);
                    props.setRememberSessionTtlSeconds(7200);
                },
                null,
                ctx -> {
                    String password = "StrongPassword123!";
                    String hash = ctx.passwordHasher().hashPassword(password);
                    seedUser(
                            ctx.jdbc(),
                            "usr_active",
                            "alice@corp.com",
                            hash,
                            "Alice",
                            UserRole.SUPER_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            DEFAULT_NOW);
                    seedUser(
                            ctx.jdbc(),
                            "usr_disabled",
                            "disabled@corp.com",
                            hash,
                            "Disabled",
                            UserRole.MEMBER,
                            UserStatus.DISABLED,
                            AuthProvider.LOCAL,
                            DEFAULT_NOW);

                    // 非法邮箱、不存在用户、停用用户均返回 invalid_credentials
                    assertThatThrownBy(
                                    () -> ctx.authService().login("not-email", password, false, "c1"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_credentials");
                    assertThatThrownBy(
                                    () -> ctx.authService().login("missing@corp.com", password, false, "c1"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_credentials");
                    assertThatThrownBy(
                                    () -> ctx.authService().login("disabled@corp.com", password, false, "c1"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_credentials");

                    // 账号级限流（5 次失败后第 6 次触发 429）
                    for (int i = 0; i < 5; i++) {
                        assertThatThrownBy(
                                        () -> ctx.authService().login("alice@corp.com", "wrong-pass", false, "ip-rate"))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("invalid_credentials");
                    }
                    assertThatThrownBy(
                                    () -> ctx.authService().login("alice@corp.com", password, false, "ip-rate"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("rate_limited")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

                    // 推进时间超过 15 分钟窗口后恢复登录，并验证可配置 rememberSessionTtlSeconds
                    ctx.clock().advanceSeconds(16 * 60);
                    IssuedAuthResult rememberIssued =
                            ctx.authService().login(" ALICE@CORP.COM ", password, true, "ip-ok");
                    assertThat(rememberIssued.user().id()).isEqualTo("usr_active");
                    assertThat(rememberIssued.maxAgeSeconds()).isEqualTo(7200);
                    assertThat(ctx.authService().authenticate(rememberIssued.token())).isNotNull();

                    // 普通会话与滑动续期验证（TTL=3600s，剩余 < 1800s 时触发续期）
                    seedDepartment(ctx.jdbc(), "dept_hq", "ext_hq", "HQ", "/dept_hq/", DEFAULT_NOW);
                    IssuedAuthResult normalIssued =
                            ctx.authService().login("alice@corp.com", password, false, "ip-ok");
                    assertThat(normalIssued.maxAgeSeconds()).isEqualTo(3600);
                    AuthContext initialCtx = ctx.authService().authenticate(normalIssued.token());
                    assertThat(initialCtx).isNotNull();
                    assertThat(
                                    ctx.authSessionPort()
                                            .isSessionActive(
                                                    "usr_active",
                                                    initialCtx.sessionId(),
                                                    ctx.clock().instant()))
                            .isTrue();
                    // 真实 AuthSessionPortAdapter + OrgService 联调：合法超管可执行组织管理操作
                    assertThat(ctx.orgService().listDepartments(initialCtx, false).items())
                            .extracting(d -> d.id())
                            .containsExactly("dept_hq");

                    ctx.clock().advanceSeconds(2000);
                    AuthContext extendedCtx = ctx.authService().authenticate(normalIssued.token());
                    assertThat(extendedCtx).isNotNull();

                    // 再推进 2000s（超过原 3600s 但未超过续期后时间）依然有效
                    ctx.clock().advanceSeconds(2000);
                    assertThat(ctx.authService().authenticate(normalIssued.token())).isNotNull();

                    // 登出后会话立即吊销，且组织管理复核同步拒绝
                    ctx.authService().logout(normalIssued.token());
                    assertThat(ctx.authService().authenticate(normalIssued.token())).isNull();
                    assertThat(
                                    ctx.authSessionPort()
                                            .isSessionActive(
                                                    "usr_active",
                                                    initialCtx.sessionId(),
                                                    ctx.clock().instant()))
                            .isFalse();
                    assertThatThrownBy(() -> ctx.orgService().listDepartments(initialCtx, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN);
                });
    }

    @Test
    void authenticateAndVerifySessionUserUseSingleJoinAndPreserveInactiveSemantics()
            throws Exception {
        withIsolatedSchema(
                "auth_join_path",
                props -> props.setSessionTtlSeconds(3600),
                null,
                ctx -> {
                    Instant now = ctx.clock().instant();
                    seedUser(
                            ctx.jdbc(),
                            "usr_join",
                            "join@corp.com",
                            "argon2id_test_placeholder",
                            "Join User",
                            UserRole.DEPT_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            DEFAULT_NOW);
                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET avatar_url = ?, job_title = ? WHERE id = ?",
                                    "https://avatar.example/join",
                                    "Engineer",
                                    "usr_join");
                    String rawToken = "join-path-token";
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO auth_sessions (id, user_id, token_sha256,"
                                            + " expires_at, created_at) VALUES (?, ?, ?, ?, ?)",
                                    "ses_join",
                                    "usr_join",
                                    AuthModels.sha256Hex(rawToken),
                                    Timestamp.from(now.plusSeconds(3600)),
                                    Timestamp.from(now));

                    ctx.statementCounter().reset();
                    AuthContext auth = ctx.authService().authenticate(rawToken);
                    assertThat(auth).isNotNull();
                    assertThat(auth.sessionId()).isEqualTo("ses_join");
                    assertThat(auth.user().id()).isEqualTo("usr_join");
                    assertThat(auth.user().email()).isEqualTo("join@corp.com");
                    assertThat(auth.user().displayName()).isEqualTo("Join User");
                    assertThat(auth.user().role()).isEqualTo(UserRole.DEPT_ADMIN);
                    assertThat(auth.user().status()).isEqualTo(UserStatus.ACTIVE);
                    assertThat(auth.user().authProvider()).isEqualTo(AuthProvider.LOCAL);
                    assertThat(auth.user().avatarUrl()).isEqualTo("https://avatar.example/join");
                    assertThat(auth.user().jobTitle()).isEqualTo("Engineer");
                    assertThat(ctx.statementCounter().count()).isEqualTo(1L);
                    assertThat(
                                    ctx.statementCounter()
                                            .count(
                                                    "com.athena.auth.mapper.AuthSessionMapper"
                                                            + ".findActiveSessionUserByTokenHash"))
                            .isEqualTo(1L);

                    ctx.statementCounter().reset();
                    AuthUser verified =
                            ctx.authService().verifyActiveSessionUser("usr_join", "ses_join");
                    assertThat(verified).isNotNull();
                    assertThat(verified.id()).isEqualTo("usr_join");
                    assertThat(verified.role()).isEqualTo(UserRole.DEPT_ADMIN);
                    assertThat(ctx.statementCounter().count()).isEqualTo(1L);
                    assertThat(
                                    ctx.statementCounter()
                                            .count(
                                                    "com.athena.auth.mapper.AuthSessionMapper"
                                                            + ".findActiveSessionUserByUserIdAndSessionId"))
                            .isEqualTo(1L);

                    ctx.jdbc()
                            .update(
                                    "UPDATE auth_sessions SET revoked_at = ? WHERE id = ?",
                                    Timestamp.from(now),
                                    "ses_join");
                    assertThat(ctx.authService().authenticate(rawToken)).isNull();
                    assertThat(ctx.authService().verifyActiveSessionUser("usr_join", "ses_join"))
                            .isNull();

                    ctx.jdbc()
                            .update("UPDATE auth_sessions SET revoked_at = NULL WHERE id = ?", "ses_join");
                    ctx.jdbc().update("UPDATE users SET status = 'disabled' WHERE id = ?", "usr_join");
                    assertThat(ctx.authService().authenticate(rawToken)).isNull();
                    assertThat(ctx.authService().verifyActiveSessionUser("usr_join", "ses_join"))
                            .isNull();

                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET status = 'active', deleted_at = ? WHERE id = ?",
                                    Timestamp.from(now),
                                    "usr_join");
                    assertThat(ctx.authService().authenticate(rawToken)).isNull();
                    assertThat(ctx.authService().verifyActiveSessionUser("usr_join", "ses_join"))
                            .isNull();

                    ctx.jdbc().update("UPDATE users SET deleted_at = NULL WHERE id = ?", "usr_join");
                    ctx.jdbc()
                            .update(
                                    "UPDATE auth_sessions SET expires_at = ? WHERE id = ?",
                                    Timestamp.from(now),
                                    "ses_join");
                    assertThat(ctx.authService().authenticate(rawToken)).isNull();
                    assertThat(ctx.authService().verifyActiveSessionUser("usr_join", "ses_join"))
                            .isNull();
                });
    }

    @Test
    void feishuCallbackCreatesUpdatesAndBlocksDisabledUsersViaRealHttpServer() throws Exception {
        String feishuUserJson =
                "{\"code\":0,\"data\":{\"union_id\":\"on_1\",\"open_id\":\"ou_1\","
                        + "\"name\":\"Alice\\u0000\",\"enterprise_email\":\"alice@feishu.corp\","
                        + "\"avatar_url\":\"https://avatar.example/1\","
                        + "\"employee_no\":\"E001\",\"job_title\":\"Engineer\"}}";

        withIsolatedSchemaAndFeishu(
                "auth_feishu_cb",
                props -> {},
                TestProperties.feishu()
                        .enabled(true)
                        .appId("cli_test")
                        .appSecret("sec_test")
                        .redirectUri("http://localhost:8000/api/v1/auth/feishu/callback")
                        .build(),
                feishuUserJson,
                (ctx, feishu) -> {
                    String state1 = ctx.oauthStateStore().issue("feishu", "/chat");
                    AuthService.FeishuCallbackResult created =
                            ctx.authService().handleFeishuCallback("code_1", state1);
                    assertThat(created.returnTo()).isEqualTo("/chat");
                    assertThat(created.issued().user().displayName()).isEqualTo("Alice");
                    assertThat(created.issued().user().authProvider()).isEqualTo(AuthProvider.FEISHU);
                    String feishuUserId = created.issued().user().id();

                    // 再次登录更新已有飞书账号
                    feishu.userInfoJson()
                            .set(
                                    "{\"code\":0,\"data\":{\"union_id\":\"on_1\",\"open_id\":\"ou_1\","
                                            + "\"name\":\"Alice Updated\",\"enterprise_email\":\"alice@feishu.corp\","
                                            + "\"avatar_url\":\"https://avatar.example/2\","
                                            + "\"employee_no\":\"E001\",\"job_title\":\"Staff\"}}");
                    String state2 = ctx.oauthStateStore().issue("feishu", "/workspace");
                    AuthService.FeishuCallbackResult updated =
                            ctx.authService().handleFeishuCallback("code_2", state2);
                    assertThat(updated.issued().user().id()).isEqualTo(feishuUserId);
                    assertThat(updated.issued().user().displayName()).isEqualTo("Alice Updated");

                    // 停用该用户后再次回调应吊销所有会话并抛出 403 user_disabled
                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET status = 'disabled' WHERE id = ?",
                                    feishuUserId);
                    String state3 = ctx.oauthStateStore().issue("feishu", "/");
                    assertThatThrownBy(
                                    () -> ctx.authService().handleFeishuCallback("code_3", state3))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_disabled")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN);

                    assertThat(ctx.authService().authenticate(created.issued().token())).isNull();
                    assertThat(ctx.authService().authenticate(updated.issued().token())).isNull();
                });
    }

    @Test
    void profileUpdateChangePasswordMockLoginBootstrapAndPromotePersistInRealPostgres()
            throws Exception {
        withIsolatedSchema(
                "auth_profile_ops",
                props -> props.setAuthMockEnabled(true),
                null,
                ctx -> {
                    String oldPass = "OldPassword123!";
                    String hash = ctx.passwordHasher().hashPassword(oldPass);
                    seedUser(
                            ctx.jdbc(),
                            "u_local",
                            "local@corp.com",
                            hash,
                            "Local User",
                            UserRole.DEPT_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            DEFAULT_NOW);
                    seedUser(
                            ctx.jdbc(),
                            "u_feishu",
                            "feishu@corp.com",
                            null,
                            "Feishu User",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.FEISHU,
                            DEFAULT_NOW);
                    seedUser(
                            ctx.jdbc(),
                            "u_mock_active",
                            "mock1@mock.local",
                            null,
                            "Mock Active",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.MOCK,
                            DEFAULT_NOW);
                    seedUser(
                            ctx.jdbc(),
                            "u_mock_disabled",
                            "mock2@mock.local",
                            null,
                            "Mock Disabled",
                            UserRole.MEMBER,
                            UserStatus.DISABLED,
                            AuthProvider.MOCK,
                            DEFAULT_NOW);
                    seedDepartment(ctx.jdbc(), "dept_rd", "ext_rd", "RD", "/dept_rd/", DEFAULT_NOW);
                    seedUserDepartment(ctx.jdbc(), "u_local", "dept_rd", true);
                    seedDeptAdminScope(ctx.jdbc(), "u_local", "dept_rd", "u_local", DEFAULT_NOW);
                    ctx.jdbc().update("UPDATE users SET employee_no = ? WHERE id = ?", "U9001", "u_local");

                    // 双会话登录
                    IssuedAuthResult sess1 = ctx.authService().login("local@corp.com", oldPass, false, "c1");
                    IssuedAuthResult sess2 = ctx.authService().login("local@corp.com", oldPass, false, "c2");
                    AuthContext auth1 = ctx.authService().authenticate(sess1.token());
                    assertThat(auth1).isNotNull();

                    // getMe & updateMe
                    UserResponse me = ctx.authService().getMe(auth1);
                    assertThat(me.departments()).hasSize(1);
                    assertThat(me.managedDepartmentIds()).containsExactly("dept_rd");
                    assertThat(me.employeeNo()).isEqualTo("U9001");

                    UserResponse updatedMe = ctx.authService().updateMe(auth1, "  Renamed User  ");
                    assertThat(updatedMe.displayName()).isEqualTo("Renamed User");

                    // changePassword: 错误旧密码、过短新密码、成功修改并吊销其他会话
                    assertThatThrownBy(
                                    () -> ctx.authService().changePassword(auth1, "wrong-old", "NewPassword123!"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("current_password_invalid");
                    assertThatThrownBy(
                                    () -> ctx.authService().changePassword(auth1, oldPass, "short"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("password_invalid");

                    ctx.authService().changePassword(auth1, oldPass, "NewPassword123!");
                    assertThat(ctx.authService().authenticate(sess1.token())).isNotNull();
                    assertThat(ctx.authService().authenticate(sess2.token())).isNull();

                    // 非本地用户不支持改密
                    AuthContext feishuCtx =
                            new AuthContext(
                                    new AuthUser(
                                            "u_feishu",
                                            "feishu@corp.com",
                                            "Feishu User",
                                            UserStatus.ACTIVE,
                                            UserRole.MEMBER,
                                            AuthProvider.FEISHU,
                                            null,
                                            null,
                                            DEFAULT_NOW,
                                            DEFAULT_NOW),
                                    "ses_f");
                    assertThatThrownBy(
                                    () -> ctx.authService().changePassword(feishuCtx, "any", "NewPassword123!"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("password_change_not_supported");

                    // Mock 登录列表与校验
                    MockUserListResponse mockList = ctx.authService().listMockUsers();
                    assertThat(mockList.items()).extracting(i -> i.id()).containsExactly("u_mock_active");

                    assertThatThrownBy(() -> ctx.authService().mockLogin("u_mock_disabled"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_credentials");
                    IssuedAuthResult mockIssued = ctx.authService().mockLogin(" u_mock_active ");
                    assertThat(mockIssued.user().id()).isEqualTo("u_mock_active");

                    // 测试环境选择账号列出所有活跃账号，不区分认证来源
                    MockUserListResponse testAccounts = ctx.authService().listTestAccounts();
                    assertThat(testAccounts.items())
                            .extracting(i -> i.id())
                            .containsExactlyInAnyOrder("u_local", "u_feishu", "u_mock_active");
                    assertThat(ctx.authService().testLogin(" u_local ").user().id()).isEqualTo("u_local");
                    assertThat(ctx.authService().testLogin("u_feishu").user().id()).isEqualTo("u_feishu");
                    assertThatThrownBy(() -> ctx.authService().testLogin("u_mock_disabled"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_credentials");
                    assertThatThrownBy(() -> ctx.authService().testLogin("missing_user"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mock_user_not_found");

                    // bootstrapSuperAdmin 创建、重置及非本地冲突
                    AuthService.BootstrapSuperAdminResult createdAdmin =
                            ctx.authService().bootstrapSuperAdmin("Admin@Corp.COM", "SuperSecret123!", null);
                    assertThat(createdAdmin.created()).isTrue();
                    assertThat(createdAdmin.user().email()).isEqualTo("admin@corp.com");
                    assertThat(createdAdmin.user().displayName()).isEqualTo("Super Admin");

                    AuthService.BootstrapSuperAdminResult resetAdmin =
                            ctx.authService().bootstrapSuperAdmin("admin@corp.com", "SuperSecret456!", "Boss");
                    assertThat(resetAdmin.created()).isFalse();
                    assertThat(resetAdmin.user().displayName()).isEqualTo("Boss");

                    assertThatThrownBy(
                                    () -> ctx.authService().bootstrapSuperAdmin("feishu@corp.com", "SuperSecret456!", "X"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_promotion_unavailable");

                    // promoteAdmin 按 userId 与按 email 提权
                    assertThat(ctx.authService().promoteAdmin(null, "u_mock_active").role())
                            .isEqualTo(UserRole.SUPER_ADMIN);
                    assertThat(ctx.authService().promoteAdmin("LOCAL@CORP.COM", null).role())
                            .isEqualTo(UserRole.SUPER_ADMIN);
                });
    }
}
