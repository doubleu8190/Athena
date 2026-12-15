package com.athena.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.AthenaProperties;
import com.athena.org.client.FeishuClient;
import com.athena.org.service.OrgService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

class OpsCliRunnerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-11-30T00:00:00Z");

    private record RunnerHarness(
            OpsCliRunner runner, ByteArrayOutputStream stdout, ByteArrayOutputStream stderr) {}

    private static RunnerHarness createHarness(String stdinContent, OrgService orgService) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        OpsCliRunner runner =
                new OpsCliRunner(
                        null,
                        orgService,
                        null,
                        null,
                        Clock.fixed(FIXED_NOW, ZoneOffset.UTC),
                        new PrintStream(stdout, true, StandardCharsets.UTF_8),
                        new PrintStream(stderr, true, StandardCharsets.UTF_8),
                        new ByteArrayInputStream(stdinContent.getBytes(StandardCharsets.UTF_8)));
        return new RunnerHarness(runner, stdout, stderr);
    }

    @Test
    void run_missingAndUnknownSubcommandReturnExitCode2() {
        RunnerHarness harness = createHarness("", null);
        harness.runner().run(new DefaultApplicationArguments());
        assertThat(harness.runner().getExitCode()).isEqualTo(2);
        assertThat(harness.stderr().toString(StandardCharsets.UTF_8))
                .contains("--athena.cli=<subcommand> is required");

        int unknownCode =
                harness.runner().execute(new DefaultApplicationArguments("--athena.cli=unknown-cmd"));
        assertThat(unknownCode).isEqualTo(2);
        assertThat(harness.stderr().toString(StandardCharsets.UTF_8))
                .contains("unknown cli subcommand");
    }

    @Test
    void bootstrapSuperAdmin_validatesEmailAndPasswordStrengthBeforeCallingService() {
        RunnerHarness missingEmail = createHarness("", null);
        assertThat(
                        missingEmail
                                .runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=bootstrap-super-admin",
                                                "--password=StrongPassw0rd!")))
                .isEqualTo(2);
        assertThat(missingEmail.stderr().toString(StandardCharsets.UTF_8))
                .contains("--email is required");

        RunnerHarness weakStdin = createHarness("shortpass\n", null);
        assertThat(
                        weakStdin
                                .runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=bootstrap-super-admin",
                                                "--email=admin@athena.local",
                                                "--password-stdin")))
                .isEqualTo(1);
        assertThat(weakStdin.stderr().toString(StandardCharsets.UTF_8))
                .contains("password_invalid");

        RunnerHarness weakFlag = createHarness("", null);
        assertThat(
                        weakFlag
                                .runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=bootstrap-super-admin",
                                                "--email=admin@athena.local",
                                                "--password=short")))
                .isEqualTo(1);
    }

    @Test
    void promoteAdmin_requiresEmailOrUserId() {
        RunnerHarness harness = createHarness("", null);
        int code = harness.runner().execute(new DefaultApplicationArguments("--athena.cli=promote-admin"));
        assertThat(code).isEqualTo(2);
        assertThat(harness.stderr().toString(StandardCharsets.UTF_8))
                .contains("--email or --user-id is required");
    }

    @Test
    void syncFeishuOrg_returnsExitCode1WhenFeishuDisabled() {
        AthenaProperties props = new AthenaProperties();
        props.getFeishu().setEnabled(false);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        FeishuClient feishuClient = new FeishuClient(props.getFeishu(), clock);
        OrgService orgService = new OrgService(null, null, null, null, null, feishuClient, null, clock);

        RunnerHarness harness = createHarness("", orgService);
        int code = harness.runner().execute(new DefaultApplicationArguments("--athena.cli=sync-feishu-org"));
        assertThat(code).isEqualTo(1);
        assertThat(harness.stderr().toString(StandardCharsets.UTF_8)).contains("feishu_not_enabled");
    }

    @Test
    void fileMaintenanceAndKnowledgeReindex_enforceSafetyFlagsAndOptionBounds() {
        RunnerHarness harness = createHarness("", null);

        assertThat(
                        harness.runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=file-maintenance", "--execute")))
                .isEqualTo(2);
        assertThat(harness.stderr().toString(StandardCharsets.UTF_8))
                .contains("--execute requires --confirm-all-writers-stopped");

        assertThat(
                        harness.runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=file-maintenance",
                                                "--retention-seconds=10")))
                .isEqualTo(2);
        assertThat(
                        harness.runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=file-maintenance", "--page-size=0")))
                .isEqualTo(2);
        assertThat(
                        harness.runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=file-maintenance",
                                                "--delete-batch-size=0")))
                .isEqualTo(2);
        assertThat(
                        harness.runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=file-maintenance", "--page-size=abc")))
                .isEqualTo(2);
        assertThat(
                        harness.runner()
                                .execute(
                                        new DefaultApplicationArguments(
                                                "--athena.cli=knowledge-reindex")))
                .isEqualTo(2);
        assertThat(harness.stderr().toString(StandardCharsets.UTF_8))
                .contains("knowledge_reindex_requires_writers_stopped");
    }
}
