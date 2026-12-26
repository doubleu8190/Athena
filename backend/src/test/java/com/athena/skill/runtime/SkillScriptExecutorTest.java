package com.athena.skill.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.JacksonConfig;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.security.enums.UserRole;
import com.athena.skill.SkillIntegrationTestSupport;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillDependencyCheckStatus;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillDependencyItemResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillPackageResourceResponse;
import com.athena.skill.model.SkillModels.SkillScriptResponse;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

class SkillScriptExecutorTest {

    @TempDir Path tempDir;

    @Test
    void requiresPersistedToolCallIdAndRejectsInvalidParametersInRealDb() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_exec_valid",
                props -> props.tempRoot(tempDir.toString()).executionTimeoutSeconds(2),
                ctx -> {
                    assertEquals(Duration.ofSeconds(2), ctx.scriptExecutor().getExecutionTimeout());
                    SkillEntity skill = new SkillEntity();
                    skill.setId("skill_1");
                    SkillVersionEntity version = new SkillVersionEntity();
                    version.setId("ver_1");
                    version.setSkillId("skill_1");
                    version.setObjectKey("skills/skill_1/ver_1.zip");
                    version.setManifest(
                            new SkillManifest(
                                    1,
                                    "test",
                                    "test",
                                    "d",
                                    List.of(),
                                    "",
                                    List.of(
                                            new SkillScriptResponse(
                                                    "scripts/hang.py",
                                                    "参数校验测试",
                                                    "测试脚本参数拦截",
                                                    Map.of(
                                                            "type",
                                                            "object",
                                                            "properties",
                                                            Map.of(
                                                                    "month",
                                                                    Map.of(
                                                                            "type",
                                                                            "string",
                                                                            "minLength",
                                                                            7)),
                                                            "required",
                                                            List.of("month")))),
                                    List.of()));

                    for (String missingId : new String[] {null, " "}) {
                        DomainException error =
                                assertThrows(
                                        DomainException.class,
                                        () ->
                                                ctx.scriptExecutor()
                                                        .executeScript(
                                                                "run_1",
                                                                "sess_1",
                                                                missingId,
                                                                skill,
                                                                version,
                                                                "scripts/hang.py",
                                                                Map.of(),
                                                                List.of(),
                                                                null));
                        assertEquals("tool_context_invalid", error.getCode());
                    }

                    DomainException ex =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.scriptExecutor()
                                                    .executeScript(
                                                            "run_1",
                                                            "sess_1",
                                                            "call_1",
                                                            skill,
                                                            version,
                                                            "scripts/hang.py",
                                                            Map.of("month", 2026),
                                                            List.of(),
                                                            null));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
                    assertEquals("tool_arguments_invalid", ex.getCode());
                    assertEquals(0L, ctx.executionMapper().selectCount(null));
                    try (var stream = Files.list(tempDir)) {
                        assertEquals(0L, stream.count());
                    }
                });
    }

    @Test
    void hangingScriptTriggersTimeoutAndKillsProcessQuickly() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_exec_timeout",
                props ->
                        props.tempRoot(tempDir.toString())
                                // 使用 /bin/sh 执行 sleep 10 模拟挂起脚本，验证异步 stdout 读取不会阻塞超时强杀
                                .pythonExecutable("/bin/sh")
                                .executionTimeoutSeconds(1),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    SkillIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_1", "call_hang_1", now);

                    byte[] zipBytes =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            "---\nname: test\ndescription: d\nslug: hang-test\n---\n# g\n",
                                            "scripts/hang.py",
                                            "echo started; sleep 10\n"));
                    var imported =
                            ctx.skillService()
                                    .importPackage(
                                            SkillIntegrationTestSupport.authContext(
                                                    "usr_1", UserRole.SUPER_ADMIN, now),
                                            zipBytes,
                                            "idem-hang-1",
                                            "v1",
                                            "company",
                                            null,
                                            null);
                    SkillEntity skill = ctx.skillMapper().selectById(imported.id());
                    SkillVersionEntity version =
                            ctx.versionMapper().selectById(imported.currentVersionId());
                    // 将 hang.py 声明到 manifest 以便直接触发脚本执行
                    version.setManifest(
                            new SkillManifest(
                                    1,
                                    "hang-test",
                                    "test",
                                    "d",
                                    List.of(),
                                    "# g\n",
                                    List.of(
                                            new SkillScriptResponse(
                                                    "scripts/hang.py",
                                                    "挂起测试",
                                                    "测试超时",
                                                    Map.of("type", "object"))),
                                    version.getManifest().files()));
                    ctx.versionMapper().updateById(version);

                    long startMs = System.currentTimeMillis();
                    ScriptExecutionOutcome outcome =
                            ctx.scriptExecutor()
                                    .executeScript(
                                            "run_1",
                                            "sess_1",
                                            "call_hang_1",
                                            skill,
                                            version,
                                            "scripts/hang.py",
                                            Map.of(),
                                            List.of(),
                                            null);
                    long elapsedMs = System.currentTimeMillis() - startMs;

                    assertFalse(outcome.success());
                    assertEquals("skill_execution_timeout", outcome.errorCode());
                    assertTrue(elapsedMs < 5000, "超时应快速终止，实际耗时 ms=" + elapsedMs);
                    try (var stream = Files.list(tempDir)) {
                        assertEquals(0L, stream.count());
                    }
                    SkillExecutionEntity persisted =
                            ctx.executionMapper().selectById(outcome.executionId());
                    assertNotNull(persisted);
                    assertEquals(SkillExecutionStatus.FAILED, persisted.getStatus());
                    assertEquals("skill_execution_timeout", persisted.getErrorCode());
                });
    }

    @Test
    void supportsBashSkillScriptAndPersistsRealArtifactsAndJsonbTypeHandlers() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_exec_bash",
                props -> props.tempRoot(tempDir.toString()).executionTimeoutSeconds(10),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    var admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_1", "rtcall_sh_1", now);

                    String skillMd =
                            """
                            ---
                            name: bash-skill
                            description: d
                            slug: bash-skill
                            dependencies:
                              - pandas>=2.0
                            scripts:
                              - path: scripts/build.sh
                                label: 生成报告
                                purpose: Bash 报告生成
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
                                            "scripts/build.sh",
                                            "#!/usr/bin/env bash\necho bash_ok\necho result > outputs/report.txt\n"));

                    var imported =
                            ctx.skillService()
                                    .importPackage(
                                            admin, zipBytes, "idem-bash-1", "v1", "company", null, null);
                    SkillEntity skill = ctx.skillMapper().selectById(imported.id());
                    SkillVersionEntity version =
                            ctx.versionMapper().selectById(imported.currentVersionId());

                    // 1. 验证真实 Bash 脚本执行 + 产物落库 + 执行日志上传至 MinIO
                    ScriptExecutionOutcome outcome =
                            ctx.scriptExecutor()
                                    .executeScript(
                                            "run_1",
                                            "sess_1",
                                            "rtcall_sh_1",
                                            skill,
                                            version,
                                            "scripts/build.sh",
                                            Map.of(),
                                            List.of(),
                                            "usr_1");

                    assertTrue(outcome.success());
                    assertTrue(outcome.outputText().contains("bash_ok"));
                    assertEquals(1, outcome.artifacts().size());
                    SavedArtifactInfo artifact = outcome.artifacts().get(0);
                    assertEquals("report.txt", artifact.filename());
                    assertEquals("text/plain", artifact.mimeType());

                    // 2. 验证 PostgreSQL 中 JSONB 列（result_artifacts / dependency_check / manifest）的 snake_case 往返
                    ObjectMapper mapper = JacksonConfig.sharedJsonMapper();
                    String artifactsRaw =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT result_artifacts::text FROM skill_executions WHERE id = ?",
                                            String.class,
                                            outcome.executionId());
                    JsonNode artTree = mapper.readTree(artifactsRaw);
                    assertEquals(artifact.fileId(), artTree.get(0).get("file_id").asText());
                    assertEquals("text/plain", artTree.get(0).get("mime_type").asText());
                    assertEquals(0, artTree.get(0).get("output_index").asInt());

                    SkillExecutionEntity reloadedExec =
                            ctx.executionMapper().selectById(outcome.executionId());
                    assertEquals(outcome.artifacts(), reloadedExec.getResultArtifacts());
                    assertNotNull(reloadedExec.getLogObjectKey());

                    // 3. 验证 SkillDependencyCheckTypeHandler & SkillManifestTypeHandler 含细粒度字段与历史未知字段兼容
                    Instant checkedAt = Instant.parse("2026-12-10T10:00:00Z");
                    SkillDependencyCheckResponse customCheck =
                            new SkillDependencyCheckResponse(
                                    SkillDependencyCheckStatus.SATISFIED,
                                    "3.12",
                                    "CPython",
                                    checkedAt,
                                    List.of(
                                            new SkillDependencyItemResponse(
                                                    "pandas>=2.0", "pandas", true, "2.2.0", "ok", true)));
                    SkillManifest customManifest =
                            new SkillManifest(
                                    1,
                                    "bash-skill",
                                    "HR合规审计",
                                    "扫描异常",
                                    List.of("pandas>=2.0"),
                                    "# Guide",
                                    List.of(
                                            new SkillScriptResponse(
                                                    "scripts/build.sh",
                                                    "月度审计",
                                                    "扫描考勤异常",
                                                    Map.of("type", "object", "required", List.of("month")))),
                                    List.of(
                                            new SkillPackageResourceResponse(
                                                    "SKILL.md", 128L, "abc123", true)));
                    version.setDependencyCheck(customCheck);
                    version.setManifest(customManifest);
                    ctx.versionMapper().updateById(version);

                    SkillVersionEntity reloadedVer = ctx.versionMapper().selectById(version.getId());
                    assertEquals(customCheck, reloadedVer.getDependencyCheck());
                    assertEquals(customManifest, reloadedVer.getManifest());

                    // 历史含未知字段和精简字段的 JSONB 反序列化兼容
                    ctx.jdbc()
                            .update(
                                    "UPDATE skill_versions SET dependency_check = ?::jsonb,"
                                            + " manifest = ?::jsonb WHERE id = ?",
                                    "{\"status\":\"satisfied\",\"legacy_extra\":1}",
                                    "{\"name\":\"Legacy Skill\",\"extra_field\":true}",
                                    version.getId());
                    SkillVersionEntity legacyVer = ctx.versionMapper().selectById(version.getId());
                    assertEquals(
                            SkillDependencyCheckStatus.SATISFIED,
                            legacyVer.getDependencyCheck().status());
                    assertEquals("unknown", legacyVer.getDependencyCheck().pythonVersion());
                    assertEquals(1, legacyVer.getManifest().version());
                    assertEquals("Legacy Skill", legacyVer.getManifest().name());
                    assertEquals("", legacyVer.getManifest().description());
                    assertEquals(List.of(), legacyVer.getManifest().scripts());
                    assertEquals(SkillFormat.PACKAGE, skill.getFormat());
                    assertEquals(VisibilityScope.COMPANY, skill.getVisibilityScope());
                });
    }

    @Test
    void supportsNodeJsSkillScriptDispatchAndPersistsReturnedArtifacts() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_exec_node",
                props -> props.tempRoot(tempDir.toString()).executionTimeoutSeconds(10),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    var admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_n1", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "usr_n1", "sess_n1", "run_n1", "rtcall_node_1", now);

                    String skillMd =
                            """
                            ---
                            name: node-skill
                            description: Node.js skill test
                            slug: node-skill
                            scripts:
                              - path: scripts/calc.js
                                label: Node 计算
                                purpose: Node.js 计算产出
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
                                            "scripts/calc.js",
                                            "console.log('node_ok');\n"));
                    var imported =
                            ctx.skillService()
                                    .importPackage(
                                            admin, zipBytes, "idem-node-1", "v1", "company", null, null);
                    SkillEntity skill = ctx.skillMapper().selectById(imported.id());
                    SkillVersionEntity version =
                            ctx.versionMapper().selectById(imported.currentVersionId());

                    java.util.concurrent.atomic.AtomicReference<String> capturedRuntime =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    com.athena.sandbox.SandboxExecutionClient nodeClient =
                            new com.athena.sandbox.SandboxExecutionClient() {
                                @Override
                                public com.athena.sandbox.SandboxModels.SandboxExecutionResult execute(
                                        com.athena.sandbox.SandboxModels.SandboxExecutionRequest req) {
                                    capturedRuntime.set(req.runtime());
                                    byte[] content =
                                            "{\"sum\":42}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                    return new com.athena.sandbox.SandboxModels.SandboxExecutionResult(
                                            0,
                                            false,
                                            "node_ok\n",
                                            false,
                                            List.of(
                                                    new com.athena.sandbox.SandboxModels.SandboxArtifactFile(
                                                            "result.json",
                                                            content,
                                                            content.length)),
                                            false,
                                            List.of());
                                }

                                @Override
                                public boolean isRemote() {
                                    return true;
                                }
                            };

                    SkillScriptExecutor nodeExecutor =
                            new SkillScriptExecutor(
                                    ctx.packageService(),
                                    ctx.objectStorageService(),
                                    ctx.executionMapper(),
                                    Duration.ofSeconds(10),
                                    new com.athena.tool.runtime.ToolArgumentsValidator(),
                                    nodeClient,
                                    ctx.sandboxToolExecutor());

                    ScriptExecutionOutcome outcome =
                            nodeExecutor.executeScript(
                                    "run_n1",
                                    "sess_n1",
                                    "rtcall_node_1",
                                    skill,
                                    version,
                                    "scripts/calc.js",
                                    Map.of(),
                                    List.of(),
                                    "usr_n1");

                    assertTrue(outcome.success());
                    assertEquals("node", capturedRuntime.get());
                    assertTrue(outcome.outputText().contains("node_ok"));
                    assertEquals(1, outcome.artifacts().size());
                    assertEquals("result.json", outcome.artifacts().get(0).filename());
                });
    }
}
