package com.athena.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.TestProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class LocalProcessSandboxClientExtendedTest {

    @Test
    void execute_coversValidationInlineBashArtifactsDedupeTruncationAndZipExtract() throws Exception {
        SandboxProperties sandboxProps =
                TestProperties.sandbox().maxArtifacts(2).maxArtifactBytes(50L).build();
        LocalProcessSandboxClient client =
                new LocalProcessSandboxClient(sandboxProps, SkillProperties.defaults());
        assertThat(client.isRemote()).isFalse();
        assertThat(client.isIsolatedRuntimeAvailable()).isFalse();

        // Validation errors
        assertThatThrownBy(() -> client.execute(null)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> client.execute(new SandboxExecutionRequest(
                "e1", "bash", null, null, null, "{}", null, List.of())))
                .isInstanceOf(DomainException.class);

        // Inline bash script with duplicate inputs + multiple outputs + oversized output
        String script = "echo hello\n"
                + "echo a > \"$ATHENA_SANDBOX_OUTPUT_DIR/out.txt\"\n"
                + "mkdir -p \"$ATHENA_SANDBOX_OUTPUT_DIR/sub\"\n"
                + "echo b > \"$ATHENA_SANDBOX_OUTPUT_DIR/sub/f.txt\"\n"
                + "echo c > \"$ATHENA_SANDBOX_OUTPUT_DIR/z_extra.txt\"\n"
                + "printf '%0100d' 0 > \"$ATHENA_SANDBOX_OUTPUT_DIR/big.txt\"\n";
        SandboxExecutionResult res = client.execute(new SandboxExecutionRequest(
                "e2", "bash", null, null, script, "{}", Duration.ofSeconds(10),
                List.of(
                        new SandboxInputFile("in.txt", "1".getBytes(StandardCharsets.UTF_8)),
                        new SandboxInputFile("in.txt", "2".getBytes(StandardCharsets.UTF_8)))));
        assertThat(res.exitCode()).isEqualTo(0);
        assertThat(res.output()).contains("hello");
        assertThat(res.artifacts()).hasSize(2);
        assertThat(res.artifactsTruncated()).isTrue();

        // Zip package execution with missing script -> 404
        ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipOut, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("scripts/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("scripts/ok.sh"));
            zos.write("echo from_zip\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        SandboxExecutionResult zipRes = client.execute(new SandboxExecutionRequest(
                "e3", "auto", "scripts/ok.sh", zipOut.toByteArray(), null, null, null, List.of()));
        assertThat(zipRes.exitCode()).isEqualTo(0);
        assertThat(zipRes.output()).contains("from_zip");

        assertThatThrownBy(() -> client.execute(new SandboxExecutionRequest(
                "e4", "sh", "scripts/missing.sh", zipOut.toByteArray(), null, "{}", Duration.ofSeconds(5), List.of())))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_script_missing");
    }
}
