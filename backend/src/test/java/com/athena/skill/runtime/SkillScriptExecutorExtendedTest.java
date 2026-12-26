package com.athena.skill.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.TestProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.sandbox.LocalProcessSandboxClient;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.security.enums.UserRole;
import com.athena.skill.SkillIntegrationTestSupport;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillPackageResourceResponse;
import com.athena.skill.model.SkillModels.SkillScriptResponse;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.web.DomainException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

class SkillScriptExecutorExtendedTest {

    @TempDir Path tempDir;

    @Test
    void loadGuide_readResource_andExecuteScriptErrorBranchesWithRealPgAndMinio() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_exec_ext",
                props -> props.tempRoot(tempDir.toString()).executionTimeoutSeconds(10),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    var admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u1", "s1", "r1", "tc_ok", now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u1", "s1", "r1", "tc_fail", now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u1", "s1", "r1", "tc_dom_timeout", now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u1", "s1", "r1", "tc_crash", now);

                    SkillScriptExecutor executor = ctx.scriptExecutor();
                    assertThatThrownBy(() -> executor.loadSkillGuide(null, null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_not_found");

                    String skillMd =
                            """
                            ---
                            slug: ext-skill
                            name: Skill
                            description: Ext desc
                            scripts:
                              - path: scripts/run.sh
                                label: Run
                                purpose: p
                                parameters:
                                  type: object
                                  required:
                                    - x
                              - path: scripts/fail.sh
                                label: Fail
                                purpose: fail
                                parameters:
                                  type: object
                            ---
                            # Guide
                            """;
                    byte[] zipBytes =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            skillMd,
                                            "references/readme.txt",
                                            "hello world",
                                            "templates/data.bin",
                                            "binary-bytes",
                                            "scripts/run.sh",
                                            "#!/usr/bin/env bash\necho done output\necho ok > outputs/out.txt\n",
                                            "scripts/fail.sh",
                                            "#!/usr/bin/env bash\necho boom\nexit 2\n"));
                    var imported =
                            ctx.skillService()
                                    .importPackage(
                                            admin, zipBytes, "idem-ext-1", "v1", "company", null, null);
                    SkillEntity skill = ctx.skillMapper().selectById(imported.id());
                    SkillVersionEntity ver =
                            ctx.versionMapper().selectById(imported.currentVersionId());

                    assertThat(executor.loadSkillGuide(skill, ver).trim()).isEqualTo("# Guide");
                    assertThat(executor.readSkillResource(skill, ver, "SKILL.md").trim())
                            .isEqualTo("# Guide");
                    assertThat(executor.readSkillResource(skill, ver, "references/readme.txt"))
                            .isEqualTo("hello world");
                    assertThatThrownBy(() -> executor.readSkillResource(skill, ver, "templates/data.bin"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_resource_not_text");
                    assertThatThrownBy(() -> executor.readSkillResource(skill, ver, "references/missing.txt"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_resource_not_found");

                    // 声明在 manifest 但不存在于 ZIP 包内的资源
                    SkillVersionEntity missingEntryVer = new SkillVersionEntity();
                    missingEntryVer.setId(ver.getId());
                    missingEntryVer.setSkillId(skill.getId());
                    missingEntryVer.setObjectKey(ver.getObjectKey());
                    missingEntryVer.setManifest(
                            new SkillManifest(
                                    1,
                                    "ext-skill",
                                    "Skill",
                                    "d",
                                    List.of(),
                                    "# Guide",
                                    List.of(),
                                    List.of(
                                            new SkillPackageResourceResponse(
                                                    "references/ghost.txt", 5L, "a", true))));
                    assertThatThrownBy(
                                    () ->
                                            executor.readSkillResource(
                                                    skill, missingEntryVer, "references/ghost.txt"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_resource_not_found");

                    // executeScript 参数与路径校验
                    assertThatThrownBy(
                                    () ->
                                            executor.executeScript(
                                                    "r1", "s1", " ", skill, ver, "scripts/run.sh", Map.of(), List.of(), null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("tool_context_invalid");
                    assertThatThrownBy(
                                    () ->
                                            executor.executeScript(
                                                    "r1", "s1", "tc_ok", skill, ver, "references/readme.txt", Map.of(), List.of(), null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_script_path_invalid");
                    assertThatThrownBy(
                                    () ->
                                            executor.executeScript(
                                                    "r1", "s1", "tc_ok", skill, ver, "scripts/missing.sh", Map.of(), List.of(), null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_script_not_found");
                    assertThatThrownBy(
                                    () ->
                                            executor.executeScript(
                                                    "r1", "s1", "tc_ok", skill, ver, "scripts/run.sh", Map.of(), List.of(), null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("tool_arguments_invalid");

                    // 正常执行 + 真实产物落库
                    ScriptExecutionOutcome ok =
                            executor.executeScript(
                                    "r1", "s1", "tc_ok", skill, ver, "scripts/run.sh", Map.of("x", 1), List.of(), "u1");
                    assertThat(ok.success()).isTrue();
                    assertThat(ok.outputText()).contains("done output");
                    assertThat(ok.artifacts()).hasSize(1);
                    SkillExecutionEntity okRow = ctx.executionMapper().selectById(ok.executionId());
                    assertThat(okRow.getStatus()).isEqualTo(SkillExecutionStatus.SUCCEEDED);

                    // 非零退出码
                    ScriptExecutionOutcome failed =
                            executor.executeScript(
                                    "r1", "s1", "tc_fail", skill, ver, "scripts/fail.sh", Map.of(), List.of(), "u1");
                    assertThat(failed.success()).isFalse();
                    assertThat(failed.errorCode()).isEqualTo("skill_execution_failed");

                    // 使用真实 RemoteHttpSandboxClient + 本地 JDK HttpServer 验证超时结果映射
                    ObjectStorageService unconfiguredStorage =
                            new ObjectStorageService(StorageProperties.defaults());
                    com.sun.net.httpserver.HttpServer gateway =
                            com.sun.net.httpserver.HttpServer.create(
                                    new java.net.InetSocketAddress("localhost", 0), 0);
                    gateway.createContext(
                            "/v1/execute",
                            exchange -> {
                                byte[] body =
                                        ("{\"exit_code\":124,\"timed_out\":true,"
                                                        + "\"output\":\"timed out\","
                                                        + "\"truncated\":false,\"artifacts\":[],"
                                                        + "\"artifacts_truncated\":false,"
                                                        + "\"warnings\":[]}")
                                                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                exchange.getResponseHeaders()
                                        .add("Content-Type", "application/json");
                                exchange.sendResponseHeaders(200, body.length);
                                try (java.io.OutputStream out = exchange.getResponseBody()) {
                                    out.write(body);
                                }
                            });
                    gateway.start();
                    try {
                        SandboxProperties remoteProps =
                                TestProperties.sandbox()
                                        .endpoint("http://localhost:" + gateway.getAddress().getPort())
                                        .authToken("test-sandbox-token")
                                        .build();
                        com.athena.sandbox.RemoteHttpSandboxClient remoteClient =
                                new com.athena.sandbox.RemoteHttpSandboxClient(
                                        remoteProps, new okhttp3.OkHttpClient());
                        SkillScriptExecutor timeoutExecutor =
                                new SkillScriptExecutor(
                                        ctx.packageService(),
                                        unconfiguredStorage,
                                        ctx.executionMapper(),
                                        Duration.ofSeconds(5),
                                        new ToolArgumentsValidator(),
                                        remoteClient,
                                        ctx.sandboxToolExecutor());
                        ScriptExecutionOutcome domTimeout =
                                timeoutExecutor.executeScript(
                                        "r1",
                                        "s1",
                                        "tc_dom_timeout",
                                        skill,
                                        ver,
                                        "scripts/run.sh",
                                        Map.of("x", 1),
                                        List.of(),
                                        null);
                        assertThat(domTimeout.success()).isFalse();
                        assertThat(domTimeout.errorCode()).isEqualTo("skill_execution_timeout");
                    } finally {
                        gateway.stop(0);
                    }

                    // 使用真实 LocalProcessSandboxClient + 未配置对象存储验证日志上传失败容错（不阻断执行成功）
                    SkillScriptExecutor logFailExecutor =
                            new SkillScriptExecutor(
                                    ctx.packageService(),
                                    unconfiguredStorage,
                                    ctx.executionMapper(),
                                    Duration.ofSeconds(5),
                                    new ToolArgumentsValidator(),
                                    new LocalProcessSandboxClient(
                                            ctx.sandboxProperties(), ctx.skillProperties()),
                                    ctx.sandboxToolExecutor());
                    ScriptExecutionOutcome logFail =
                            logFailExecutor.executeScript(
                                    "r1", "s1", "tc_crash", skill, ver, "scripts/run.sh", Map.of("x", 1), List.of(), null);
                    assertThat(logFail.success()).isTrue();
                    SkillExecutionEntity logFailRow =
                            ctx.executionMapper().selectById(logFail.executionId());
                    assertThat(logFailRow.getLogErrorCode()).isEqualTo("skill_log_upload_failed");

                    SkillScriptExecutor brokenPkgExecutor =
                            new SkillScriptExecutor(
                                    new SkillPackageService(unconfiguredStorage),
                                    unconfiguredStorage,
                                    ctx.executionMapper(),
                                    Duration.ofSeconds(5),
                                    new ToolArgumentsValidator(),
                                    new LocalProcessSandboxClient(
                                            ctx.sandboxProperties(), ctx.skillProperties()),
                                    ctx.sandboxToolExecutor());
                    assertThatThrownBy(
                                    () ->
                                            brokenPkgExecutor.readSkillResource(
                                                    skill, ver, "references/readme.txt"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_storage_unavailable");

                    assertThat(ver.getManifest().scripts())
                            .extracting(SkillScriptResponse::path)
                            .contains("scripts/run.sh", "scripts/fail.sh");
                });
    }

    @Test
    void oversizedLogIsTruncatedAndPersistsLogTruncatedFlag() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_exec_log_trunc",
                props -> props.tempRoot(tempDir.toString()).executionTimeoutSeconds(10),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    var admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u1", "s1", "r1", "tc_log_trunc", now);

                    String skillMd =
                            """
                            ---
                            slug: trunc-skill
                            name: Trunc Skill
                            description: Log truncation test
                            scripts:
                              - path: scripts/big.sh
                                label: Big Log
                                purpose: Emit oversized output
                                parameters:
                                  type: object
                            ---
                            # Guide
                            """;
                    byte[] zipBytes =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            skillMd,
                                            "scripts/big.sh",
                                            "#!/usr/bin/env bash\necho big\n"));
                    var imported =
                            ctx.skillService()
                                    .importPackage(
                                            admin, zipBytes, "idem-trunc-1", "v1", "company", null, null);
                    SkillEntity skill = ctx.skillMapper().selectById(imported.id());
                    SkillVersionEntity ver =
                            ctx.versionMapper().selectById(imported.currentVersionId());

                    int oversizedBytes = com.athena.sandbox.SandboxModels.MAX_LOG_BYTES + 1024;
                    String bigOutput = "A".repeat(oversizedBytes);
                    com.athena.sandbox.SandboxExecutionClient bigOutputClient =
                            new com.athena.sandbox.SandboxExecutionClient() {
                                @Override
                                public SandboxExecutionResult execute(
                                        com.athena.sandbox.SandboxModels.SandboxExecutionRequest req) {
                                    return new SandboxExecutionResult(
                                            0, false, bigOutput, false, List.of(), false, List.of());
                                }

                                @Override
                                public boolean isRemote() {
                                    return true;
                                }
                            };

                    SkillScriptExecutor executor =
                            new SkillScriptExecutor(
                                    ctx.packageService(),
                                    ctx.objectStorageService(),
                                    ctx.executionMapper(),
                                    Duration.ofSeconds(5),
                                    new ToolArgumentsValidator(),
                                    bigOutputClient,
                                    ctx.sandboxToolExecutor());

                    ScriptExecutionOutcome outcome =
                            executor.executeScript(
                                    "r1",
                                    "s1",
                                    "tc_log_trunc",
                                    skill,
                                    ver,
                                    "scripts/big.sh",
                                    Map.of(),
                                    List.of(),
                                    "u1");

                    assertThat(outcome.success()).isTrue();
                    SkillExecutionEntity persisted =
                            ctx.executionMapper().selectById(outcome.executionId());
                    assertThat(persisted.getLogTruncated()).isTrue();
                    assertThat(persisted.getLogObjectKey()).isNotBlank();
                    try (var in = ctx.objectStorageService().getStream(persisted.getLogObjectKey())) {
                        assertThat(in.readAllBytes())
                                .hasSize(com.athena.sandbox.SandboxModels.MAX_LOG_BYTES);
                    }
                });
    }
}
