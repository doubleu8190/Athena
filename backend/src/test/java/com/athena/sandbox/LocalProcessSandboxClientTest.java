package com.athena.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.TestProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalProcessSandboxClientTest {

    @TempDir Path tempDir;

    @Test
    void executesInlineBashScriptWithInputsAndCollectsOutputsAndCleansWorkDir() throws Exception {
        SkillProperties skillProps =
                TestProperties.skill().tempRoot(tempDir.toString()).build();
        LocalProcessSandboxClient client =
                new LocalProcessSandboxClient(SandboxProperties.defaults(), skillProps);
        assertFalse(client.isRemote());

        String script =
                """
                #!/usr/bin/env bash
                set -e
                cat inputs/sample.txt
                cp inputs/sample.txt outputs/copied.txt
                """;
        SandboxExecutionResult res =
                client.execute(
                        new SandboxExecutionRequest(
                                "sbx_local_1",
                                "bash",
                                null,
                                null,
                                script,
                                "{\"flag\":true}",
                                Duration.ofSeconds(10),
                                List.of(
                                        new SandboxInputFile(
                                                "sample.txt",
                                                "hello sandbox\n"
                                                        .getBytes(StandardCharsets.UTF_8)))));

        assertEquals(0, res.exitCode());
        assertFalse(res.timedOut());
        assertTrue(res.output().contains("hello sandbox"));
        assertEquals(1, res.artifacts().size());
        assertEquals("copied.txt", res.artifacts().get(0).filename());
        assertEquals(
                "hello sandbox\n",
                new String(res.artifacts().get(0).content(), StandardCharsets.UTF_8));
        try (var stream = Files.list(tempDir)) {
            assertEquals(0L, stream.count());
        }
    }

    @Test
    void deduplicatesCollidingInputFilenamesWithoutOverwriting() throws Exception {
        java.util.Set<String> allocated = new java.util.HashSet<>();
        java.util.Map<String, Integer> nextSuffix = new java.util.LinkedHashMap<>();
        assertEquals(
                "report.csv",
                SandboxModels.dedupeFilename("report.csv", allocated, nextSuffix));
        assertEquals(
                "report_2.csv",
                SandboxModels.dedupeFilename("report.csv", allocated, nextSuffix));
        assertEquals(
                "report_2_2.csv",
                SandboxModels.dedupeFilename("report_2.csv", allocated, nextSuffix));

        SkillProperties skillProps =
                TestProperties.skill().tempRoot(tempDir.toString()).build();
        LocalProcessSandboxClient client =
                new LocalProcessSandboxClient(SandboxProperties.defaults(), skillProps);

        String script =
                """
                #!/usr/bin/env bash
                set -e
                printf '1=%s|2=%s|3=%s\\n' "$(cat inputs/report.csv)" "$(cat inputs/report_2.csv)" "$(cat inputs/report_2_2.csv)"
                """;
        SandboxExecutionResult res =
                client.execute(
                        new SandboxExecutionRequest(
                                "sbx_dedupe_1",
                                "bash",
                                null,
                                null,
                                script,
                                "{}",
                                Duration.ofSeconds(10),
                                List.of(
                                        new SandboxInputFile(
                                                "report.csv",
                                                "first".getBytes(StandardCharsets.UTF_8)),
                                        new SandboxInputFile(
                                                "report.csv",
                                                "second".getBytes(StandardCharsets.UTF_8)),
                                        new SandboxInputFile(
                                                "report_2.csv",
                                                "third".getBytes(StandardCharsets.UTF_8)))));
        assertEquals(0, res.exitCode());
        assertTrue(res.output().contains("1=first|2=second|3=third"));
    }
}
