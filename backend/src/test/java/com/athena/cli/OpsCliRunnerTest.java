package com.athena.cli;


import com.athena.org.enums.AuthProvider;
import com.athena.org.enums.UserStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.athena.auth.service.AuthService;
import com.athena.auth.service.AuthService.BootstrapSuperAdminResult;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.service.OrgService;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.storage.ObjectStorageService;
import com.athena.storage.ObjectStorageService.ObjectItem;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.HttpStatus;

/**
 * 离线运维 CLI 执行器单元测试（覆盖 4 个核心子命令、密码强度校验与停写护栏）。
 */
class OpsCliRunnerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-11-30T00:00:00Z");

    private AuthService authService;
    private OrgService orgService;
    private ObjectStorageService objectStorageService;
    private SessionFileMapper sessionFileMapper;
    private ByteArrayOutputStream stdout;
    private ByteArrayOutputStream stderr;

    @BeforeEach
    void setUp() {
        authService = mock(AuthService.class);
        orgService = mock(OrgService.class);
        objectStorageService = mock(ObjectStorageService.class);
        sessionFileMapper = mock(SessionFileMapper.class);
        stdout = new ByteArrayOutputStream();
        stderr = new ByteArrayOutputStream();
    }

    private OpsCliRunner createRunner(String stdinContent) {
        return new OpsCliRunner(
                authService,
                orgService,
                objectStorageService,
                sessionFileMapper,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC),
                new PrintStream(stdout, true, StandardCharsets.UTF_8),
                new PrintStream(stderr, true, StandardCharsets.UTF_8),
                new ByteArrayInputStream(stdinContent.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void bootstrapSuperAdminShouldSucceedWithStdinPassword() {
        AuthUser admin = sampleUser("usr_1", "admin@athena.local", UserRole.SUPER_ADMIN);
        when(authService.bootstrapSuperAdmin("admin@athena.local", "StrongPassw0rd!", "Ops Admin"))
                .thenReturn(new BootstrapSuperAdminResult(admin, true));

        OpsCliRunner runner = createRunner("StrongPassw0rd!\n");
        int code = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=bootstrap-super-admin",
                "--email=admin@athena.local",
                "--display-name=Ops Admin",
                "--password-stdin"));

        assertThat(code).isZero();
        assertThat(stdout.toString(StandardCharsets.UTF_8))
                .contains("super_admin_created user_id=usr_1 email=admin@athena.local");
        verify(authService)
                .bootstrapSuperAdmin("admin@athena.local", "StrongPassw0rd!", "Ops Admin");
    }

    @Test
    void bootstrapSuperAdminShouldRejectWeakPasswordShorterThan12Chars() {
        OpsCliRunner runner = createRunner("shortpass\n");
        int code = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=bootstrap-super-admin",
                "--email=admin@athena.local",
                "--password-stdin"));

        assertThat(code).isNotZero();
        assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("password_invalid");
        verifyNoInteractions(authService);
    }

    @Test
    void bootstrapSuperAdminShouldFailWhenEmailMissing() {
        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=bootstrap-super-admin",
                "--password=StrongPassw0rd!"));

        assertThat(code).isEqualTo(2);
        assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("--email is required");
        verifyNoInteractions(authService);
    }

    @Test
    void promoteAdminShouldSupportEmailAndUserId() {
        AuthUser promotedByEmail = sampleUser("usr_2", "alice@athena.local", UserRole.SUPER_ADMIN);
        when(authService.promoteAdmin("alice@athena.local", null)).thenReturn(promotedByEmail);

        OpsCliRunner runner1 = createRunner("");
        int code1 = runner1.execute(new DefaultApplicationArguments(
                "--athena.cli=promote-admin",
                "--email=alice@athena.local"));
        assertThat(code1).isZero();
        assertThat(stdout.toString(StandardCharsets.UTF_8))
                .contains("admin_promoted user_id=usr_2 email=alice@athena.local");

        AuthUser promotedById = sampleUser("usr_3", "bob@athena.local", UserRole.SUPER_ADMIN);
        when(authService.promoteAdmin(null, "usr_3")).thenReturn(promotedById);

        OpsCliRunner runner2 = createRunner("");
        int code2 = runner2.execute(new DefaultApplicationArguments(
                "--athena.cli=promote-admin",
                "--user-id=usr_3"));
        assertThat(code2).isZero();
    }

    @Test
    void promoteAdminShouldFailWhenBothEmailAndUserIdMissing() {
        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments("--athena.cli=promote-admin"));

        assertThat(code).isEqualTo(2);
        verifyNoInteractions(authService);
    }

    @Test
    void syncFeishuOrgShouldInvokeSystemSyncAndPrintSummary() {
        when(orgService.syncFromFeishuSystem())
                .thenReturn(new FeishuSyncResponse(3, 1, 10, 2, 4, FIXED_NOW));

        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments("--athena.cli=sync-feishu-org"));

        assertThat(code).isZero();
        assertThat(stdout.toString(StandardCharsets.UTF_8))
                .contains("feishu_org_sync_completed departments_upserted=3 departments_archived=1 "
                        + "users_upserted=10 users_disabled=2 sessions_revoked=4");
    }

    @Test
    void syncFeishuOrgShouldReturnNonZeroWhenFeishuDisabled() {
        when(orgService.syncFromFeishuSystem())
                .thenThrow(new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled"));

        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments("--athena.cli=sync-feishu-org"));

        assertThat(code).isEqualTo(1);
        assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("feishu_not_enabled");
    }

    @Test
    void fileMaintenanceDryRunShouldNotDeleteObjects() {
        Instant oldTime = FIXED_NOW.minusSeconds(100_000);
        Instant recentTime = FIXED_NOW.minusSeconds(60);

        when(objectStorageService.list(anyString(), isNull(), anyInt())).thenReturn(List.of());
        when(objectStorageService.list(eq("session-files/"), isNull(), eq(1000)))
                .thenReturn(List.of(
                        new ObjectItem("session-files/aa/orphan", 100L, oldTime),
                        new ObjectItem("session-files/bb/active", 200L, oldTime),
                        new ObjectItem("session-files/cc/recent", 300L, recentTime)));
        when(sessionFileMapper.findReferencedObjectKeys(anyList()))
                .thenReturn(List.of("session-files/bb/active"));

        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments("--athena.cli=file-maintenance"));

        assertThat(code).isZero();
        assertThat(stdout.toString(StandardCharsets.UTF_8))
                .contains("\"mode\":\"dry-run\"")
                .contains("\"examined_count\":3")
                .contains("\"candidate_count\":2")
                .contains("\"referenced_count\":1")
                .contains("\"eligible_count\":1")
                .contains("\"deleted_count\":0")
                .contains("\"failed_count\":0");
        verify(objectStorageService, never()).delete(anyString());
    }

    @Test
    void fileMaintenanceExecuteRequiresWritersStoppedConfirmation() {
        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=file-maintenance",
                "--execute"));

        assertThat(code).isEqualTo(2);
        assertThat(stderr.toString(StandardCharsets.UTF_8))
                .contains("--execute requires --confirm-all-writers-stopped");
        verifyNoInteractions(objectStorageService);
    }

    @Test
    void fileMaintenanceExecuteShouldDeleteOnlyUnreferencedExpiredObjects() {
        Instant oldTime = FIXED_NOW.minusSeconds(100_000);

        when(objectStorageService.list(anyString(), isNull(), anyInt())).thenReturn(List.of());
        when(objectStorageService.list(eq("session-files/"), isNull(), eq(1000)))
                .thenReturn(List.of(
                        new ObjectItem("session-files/aa/orphan", 100L, oldTime),
                        new ObjectItem("session-files/bb/active", 200L, oldTime)));
        when(sessionFileMapper.findReferencedObjectKeys(anyList()))
                .thenReturn(List.of("session-files/bb/active"));

        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=file-maintenance",
                "--execute",
                "--confirm-all-writers-stopped"));

        assertThat(code).isZero();
        verify(objectStorageService).delete("session-files/aa/orphan");
        verify(objectStorageService, never()).delete("session-files/bb/active");
        assertThat(stdout.toString(StandardCharsets.UTF_8))
                .contains("\"mode\":\"execute\"")
                .contains("\"deleted_count\":1");
    }

    @Test
    void unknownSubcommandShouldReturnNonZero() {
        OpsCliRunner runner = createRunner("");
        int code = runner.execute(new DefaultApplicationArguments("--athena.cli=unknown-cmd"));

        assertThat(code).isEqualTo(2);
        assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("unknown cli subcommand");
    }

    private static AuthUser sampleUser(String id, String email, UserRole role) {
        return new AuthUser(
                id, email, "Test Admin", UserStatus.ACTIVE, role, AuthProvider.LOCAL, null, null, FIXED_NOW, FIXED_NOW);
    }
}
