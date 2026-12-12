package com.athena.cli;


import com.athena.org.enums.UserStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.HttpStatus;

class OpsCliRunnerExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void execute_errorPaths_bootstrapStdin_promote_andSyncFeishu() {
        AuthService authService = mock(AuthService.class);
        OrgService orgService = mock(OrgService.class);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SessionFileMapper fileMapper = mock(SessionFileMapper.class);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        ByteArrayInputStream stdin = new ByteArrayInputStream("SecretPass1234!\n".getBytes(StandardCharsets.UTF_8));
        OpsCliRunner runner = new OpsCliRunner(
                authService, orgService, storage, fileMapper,
                Clock.fixed(NOW, ZoneOffset.UTC),
                new PrintStream(outBuf), new PrintStream(errBuf), stdin);

        // Missing & unknown subcommand
        runner.run(new DefaultApplicationArguments());
        assertThat(runner.getExitCode()).isEqualTo(2);
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=unknown"))).isEqualTo(2);

        // bootstrap-super-admin via --password-stdin
        AuthUser admin = new AuthUser("usr_1", "admin@test.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, null, null, null, NOW, NOW);
        when(authService.bootstrapSuperAdmin("admin@test.com", "SecretPass1234!", "Admin"))
                .thenReturn(new BootstrapSuperAdminResult(admin, true));
        int rc = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=bootstrap-super-admin",
                "--email=admin@test.com",
                "--display-name=Admin",
                "--password-stdin"));
        assertThat(rc).isEqualTo(0);
        assertThat(outBuf.toString()).contains("super_admin_created");

        // bootstrap-super-admin invalid password length & missing email
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=bootstrap-super-admin"))).isEqualTo(2);
        assertThat(runner.execute(new DefaultApplicationArguments(
                "--athena.cli=bootstrap-super-admin", "--email=a@b.com", "--password=short"))).isEqualTo(1);

        // promote-admin missing args & DomainException & RuntimeException
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=promote-admin"))).isEqualTo(2);
        when(authService.promoteAdmin("a@b.com", null))
                .thenThrow(new DomainException(HttpStatus.NOT_FOUND, "user_not_found"));
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=promote-admin", "--email=a@b.com")))
                .isEqualTo(1);

        // sync-feishu-org unexpected error & success
        org.mockito.Mockito.doThrow(new RuntimeException("boom")).when(orgService).syncFromFeishuSystem();
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=sync-feishu-org"))).isEqualTo(1);

        org.mockito.Mockito.doReturn(new FeishuSyncResponse(1, 0, 2, 0, 0, NOW)).when(orgService).syncFromFeishuSystem();
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=sync-feishu-org"))).isEqualTo(0);
    }

    @Test
    void runFileMaintenance_validationBatchingReferenceErrorsAndDeleteFailures() {
        AuthService authService = mock(AuthService.class);
        OrgService orgService = mock(OrgService.class);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SessionFileMapper fileMapper = mock(SessionFileMapper.class);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        OpsCliRunner runner = new OpsCliRunner(
                authService, orgService, storage, fileMapper,
                Clock.fixed(NOW, ZoneOffset.UTC),
                new PrintStream(outBuf), new PrintStream(errBuf),
                new ByteArrayInputStream(new byte[0]));

        // Option validation errors
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=file-maintenance", "--execute"))).isEqualTo(2);
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=file-maintenance", "--retention-seconds=10"))).isEqualTo(2);
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=file-maintenance", "--page-size=0"))).isEqualTo(2);
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=file-maintenance", "--delete-batch-size=0"))).isEqualTo(2);
        assertThat(runner.execute(new DefaultApplicationArguments("--athena.cli=file-maintenance", "--page-size=abc"))).isEqualTo(2);

        // Execute with old unreferenced, old referenced, recent item, and delete failure
        Instant oldTime = NOW.minusSeconds(100_000);
        Instant recentTime = NOW.minusSeconds(100);
        when(storage.list(eq("session-files/"), eq(null), anyInt())).thenReturn(List.of(
                new ObjectItem("session-files/old_keep", 10, oldTime),
                new ObjectItem("session-files/old_del_ok", 10, oldTime),
                new ObjectItem("session-files/old_del_fail", 10, oldTime),
                new ObjectItem("session-files/recent", 10, recentTime)));
        when(storage.list(eq("session-files-extracted/"), eq(null), anyInt())).thenReturn(List.of());
        when(storage.list(eq("session-artifacts/"), eq(null), anyInt())).thenReturn(List.of());
        when(storage.list(eq("skills/"), eq(null), anyInt())).thenReturn(List.of());
        when(storage.list(eq("skill-logs/"), eq(null), anyInt())).thenReturn(List.of(
                new ObjectItem("skill-logs/query_err", 10, oldTime)));

        when(fileMapper.findReferencedObjectKeys(any())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(0);
            if (keys.contains("skill-logs/query_err")) {
                throw new RuntimeException("db error");
            }
            return List.of("session-files/old_keep");
        });
        doThrow(new RuntimeException("s3 error")).when(storage).delete("session-files/old_del_fail");

        int rc = runner.execute(new DefaultApplicationArguments(
                "--athena.cli=file-maintenance",
                "--execute",
                "--confirm-all-writers-stopped",
                "--delete-batch-size=2"));
        assertThat(rc).isEqualTo(1); // failed > 0
        verify(storage).delete("session-files/old_del_ok");
        assertThat(outBuf.toString()).contains("\"deleted_count\":1");
        assertThat(outBuf.toString()).contains("\"failed_count\":2");
    }
}
