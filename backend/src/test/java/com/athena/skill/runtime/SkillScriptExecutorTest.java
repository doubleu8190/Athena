package com.athena.skill.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.sandbox.LocalProcessSandboxClient;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.sandbox.SandboxWorkspaceService;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.enums.SkillDependencyCheckStatus;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillDependencyItemResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillPackageResourceResponse;
import com.athena.skill.model.SkillModels.SkillScriptResponse;
import com.athena.skill.typehandler.SavedArtifactListTypeHandler;
import com.athena.skill.typehandler.SkillDependencyCheckTypeHandler;
import com.athena.skill.typehandler.SkillManifestTypeHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import org.apache.ibatis.type.JdbcType;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PGobject;

class SkillScriptExecutorTest {

    @TempDir Path tempDir;

    @Test
    void requiresPersistedToolCallIdBeforeStartingScript() {
        SkillExecutionMapper mapper = mock(SkillExecutionMapper.class);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SkillScriptExecutor executor = new SkillScriptExecutor(new AthenaProperties(),
                new SkillPackageService(storage), storage, mapper, Duration.ofSeconds(1));
        for (String missingId : new String[] {null, " "}) {
            DomainException error = assertThrows(DomainException.class, () -> executor.executeScript(
                    "run_1", "sess_1", missingId, new SkillEntity(), new SkillVersionEntity(),
                    "scripts/report.py", Map.of(), List.of()));
            assertEquals("tool_context_invalid", error.getCode());
        }
        verifyNoInteractions(mapper, storage);
    }

    @Test
    void hangingScriptTriggersTimeoutAndKillsProcessQuickly() throws Exception {
        AthenaProperties props = new AthenaProperties();
        props.getSkill().setTempRoot(tempDir.toString());
        // 使用 /bin/sh 执行 sleep 10 模拟挂起脚本，验证异步 stdout 读取不会阻塞超时强杀
        props.getSkill().setPythonExecutable("/bin/sh");

        ObjectStorageService storage = mock(ObjectStorageService.class);
        SkillPackageService packageService = new SkillPackageService(storage);
        SkillExecutionMapper executionMapper = mock(SkillExecutionMapper.class);

        byte[] zipBytes = buildSleepZip();
        when(storage.getStream("skills/skill_1/ver_1.zip"))
                .thenReturn(new ByteArrayInputStream(zipBytes));

        SkillScriptExecutor executor =
                new SkillScriptExecutor(
                        props,
                        packageService,
                        storage,
                        executionMapper,
                        Duration.ofMillis(150));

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
                                        "挂起测试",
                                        "测试超时",
                                        Map.of("type", "object"))),
                        List.of()));

        long startMs = System.currentTimeMillis();
        ScriptExecutionOutcome outcome =
                executor.executeScript(
                        "run_1",
                        "sess_1",
                        "call_1",
                        skill,
                        version,
                        "scripts/hang.py",
                        Map.of(),
                        List.of());
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertFalse(outcome.success());
        assertEquals("skill_execution_timeout", outcome.errorCode());
        assertTrue(elapsedMs < 3000, "超时应快速终止，实际耗时 ms=" + elapsedMs);
        // 验证临时目录已在 finally 中清理干净
        try (var stream = Files.list(tempDir)) {
            assertEquals(0L, stream.count());
        }
        verify(executionMapper).insert(any(SkillExecutionEntity.class));
        verify(executionMapper).updateById(any(SkillExecutionEntity.class));
    }

    @Test
    void rejectsInvalidScriptParametersBeforeCreatingExecutionRecord() throws Exception {
        AthenaProperties props = new AthenaProperties();
        props.getSkill().setTempRoot(tempDir.toString());
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SkillPackageService packageService = new SkillPackageService(storage);
        SkillExecutionMapper executionMapper = mock(SkillExecutionMapper.class);

        SkillScriptExecutor executor =
                new SkillScriptExecutor(
                        props, packageService, storage, executionMapper, Duration.ofMillis(150));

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
                                                        Map.of("type", "string", "minLength", 7)),
                                                "required",
                                                List.of("month")))),
                        List.of()));

        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                executor.executeScript(
                                        "run_1",
                                        "sess_1",
                                        "call_1",
                                        skill,
                                        version,
                                        "scripts/hang.py",
                                        Map.of("month", 2026),
                                        List.of()));

        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("tool_arguments_invalid", ex.getCode());
        verify(executionMapper, never()).insert(any(SkillExecutionEntity.class));
        try (var stream = Files.list(tempDir)) {
            assertEquals(0L, stream.count());
        }
    }

    private static byte[] buildSleepZip() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write("---\nname: test\ndescription: d\nslug: test\n---\n# g\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("scripts/hang.py"));
            zos.write("echo started; sleep 10\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    @Test
    void supportsBashSkillScriptAndPersistsOutputsViaSandbox() throws Exception {
        AthenaProperties props = new AthenaProperties();
        props.getSkill().setTempRoot(tempDir.toString());
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SkillPackageService packageService = new SkillPackageService(storage);
        SkillExecutionMapper executionMapper = mock(SkillExecutionMapper.class);
        SandboxWorkspaceService workspaceService = mock(SandboxWorkspaceService.class);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write("---\nname: bash-skill\ndescription: d\nslug: bash-skill\n---\n# g\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("scripts/build.sh"));
            zos.write("#!/usr/bin/env bash\necho bash_ok\necho result > outputs/report.txt\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        when(storage.getStream("skills/skill_sh/ver_1.zip"))
                .thenReturn(new ByteArrayInputStream(baos.toByteArray()));
        when(workspaceService.loadInputFiles("sess_1", "usr_1", List.of())).thenReturn(List.of());
        when(workspaceService.persistArtifacts(any(), any(), any(), any()))
                .thenReturn(
                        List.of(
                                new SavedArtifactInfo(
                                        "file_out_1", "report.txt", "text/plain", 7L, 0)));

        SandboxExecutionClient localClient =
                new LocalProcessSandboxClient(props.getSandbox(), props.getSkill());
        SkillScriptExecutor executor =
                new SkillScriptExecutor(
                        props,
                        packageService,
                        storage,
                        executionMapper,
                        Duration.ofSeconds(5),
                        new ToolArgumentsValidator(),
                        localClient,
                        workspaceService);

        SkillEntity skill = new SkillEntity();
        skill.setId("skill_sh");
        SkillVersionEntity version = new SkillVersionEntity();
        version.setId("ver_1");
        version.setSkillId("skill_sh");
        version.setObjectKey("skills/skill_sh/ver_1.zip");
        version.setManifest(
                new SkillManifest(
                        1,
                        "bash-skill",
                        "bash-skill",
                        "d",
                        List.of(),
                        "",
                        List.of(
                                new SkillScriptResponse(
                                        "scripts/build.sh",
                                        "生成报告",
                                        "Bash 报告生成",
                                        Map.of("type", "object"))),
                        List.of()));

        ScriptExecutionOutcome outcome =
                executor.executeScript(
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
        assertEquals("file_out_1", outcome.artifacts().get(0).fileId());
    }

    @Test
    void savedArtifactAndDependencyCheckTypeHandlersRoundTripSnakeCaseJsonb() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // 1. SavedArtifactListTypeHandler
        SavedArtifactListTypeHandler artifactHandler = new SavedArtifactListTypeHandler();
        PreparedStatement artPs = mock(PreparedStatement.class);
        List<SavedArtifactInfo> artifacts =
                List.of(new SavedArtifactInfo("file_1", "out.csv", "text/csv", 42L, 0));
        artifactHandler.setNonNullParameter(artPs, 1, artifacts, JdbcType.OTHER);
        ArgumentCaptor<Object> artCaptor = ArgumentCaptor.forClass(Object.class);
        verify(artPs).setObject(org.mockito.ArgumentMatchers.eq(1), artCaptor.capture());
        PGobject artPg = (PGobject) artCaptor.getValue();
        assertEquals("jsonb", artPg.getType());
        JsonNode artTree = mapper.readTree(artPg.getValue());
        assertEquals("file_1", artTree.get(0).get("file_id").asText());
        assertEquals("text/csv", artTree.get(0).get("mime_type").asText());
        assertEquals(42L, artTree.get(0).get("size_bytes").asLong());
        assertEquals(0, artTree.get(0).get("output_index").asInt());

        ResultSet artRs = mock(ResultSet.class);
        when(artRs.getString("result_artifacts")).thenReturn(artPg.getValue());
        assertEquals(artifacts, artifactHandler.getNullableResult(artRs, "result_artifacts"));

        // 2. SkillDependencyCheckTypeHandler
        SkillDependencyCheckTypeHandler depHandler = new SkillDependencyCheckTypeHandler();
        PreparedStatement depPs = mock(PreparedStatement.class);
        Instant checkedAt = Instant.parse("2026-12-10T10:00:00Z");
        SkillDependencyCheckResponse check =
                new SkillDependencyCheckResponse(
                        SkillDependencyCheckStatus.SATISFIED,
                        "3.12",
                        "CPython",
                        checkedAt,
                        List.of(
                                new SkillDependencyItemResponse(
                                        "pandas>=2.0", "pandas", true, "2.2.0", "ok", true)));
        depHandler.setNonNullParameter(depPs, 1, check, JdbcType.OTHER);
        ArgumentCaptor<Object> depCaptor = ArgumentCaptor.forClass(Object.class);
        verify(depPs).setObject(org.mockito.ArgumentMatchers.eq(1), depCaptor.capture());
        PGobject depPg = (PGobject) depCaptor.getValue();
        assertEquals("jsonb", depPg.getType());
        JsonNode depTree = mapper.readTree(depPg.getValue());
        assertEquals("3.12", depTree.get("python_version").asText());
        assertEquals("CPython", depTree.get("python_implementation").asText());
        assertEquals("2026-12-10T10:00:00Z", depTree.get("checked_at").asText());
        assertEquals("pandas", depTree.get("items").get(0).get("package_name").asText());
        assertTrue(depTree.get("items").get(0).get("marker_applies").asBoolean());

        ResultSet depRs = mock(ResultSet.class);
        when(depRs.getString("dependency_check")).thenReturn(depPg.getValue());
        assertEquals(check, depHandler.getNullableResult(depRs, "dependency_check"));

        // 兼容历史含未知字段和精简字段的 JSONB
        when(depRs.getString("dependency_check"))
                .thenReturn("{\"status\":\"satisfied\",\"legacy_extra\":1}");
        SkillDependencyCheckResponse legacy =
                depHandler.getNullableResult(depRs, "dependency_check");
        assertEquals(SkillDependencyCheckStatus.SATISFIED, legacy.status());
        assertEquals("unknown", legacy.pythonVersion());
        assertEquals("CPython", legacy.pythonImplementation());
        assertEquals(List.of(), legacy.items());

        // 3. SkillManifestTypeHandler
        SkillManifestTypeHandler manifestHandler = new SkillManifestTypeHandler();
        PreparedStatement manPs = mock(PreparedStatement.class);
        SkillManifest manifest =
                new SkillManifest(
                        1,
                        "hr-audit",
                        "HR合规审计",
                        "扫描异常",
                        List.of("pandas>=2.0"),
                        "# Guide",
                        List.of(
                                new SkillScriptResponse(
                                        "scripts/audit.py",
                                        "月度审计",
                                        "扫描考勤异常",
                                        Map.of("type", "object", "required", List.of("month")))),
                        List.of(
                                new SkillPackageResourceResponse(
                                        "SKILL.md", 128L, "abc123", true)));
        manifestHandler.setNonNullParameter(manPs, 1, manifest, JdbcType.OTHER);
        ArgumentCaptor<Object> manCaptor = ArgumentCaptor.forClass(Object.class);
        verify(manPs).setObject(org.mockito.ArgumentMatchers.eq(1), manCaptor.capture());
        PGobject manPg = (PGobject) manCaptor.getValue();
        assertEquals("jsonb", manPg.getType());
        JsonNode manTree = mapper.readTree(manPg.getValue());
        assertEquals(1, manTree.get("version").asInt());
        assertEquals("hr-audit", manTree.get("slug").asText());
        assertEquals(128L, manTree.get("files").get(0).get("size_bytes").asLong());
        assertEquals("scripts/audit.py", manTree.get("scripts").get(0).get("path").asText());

        ResultSet manRs = mock(ResultSet.class);
        when(manRs.getString("manifest")).thenReturn(manPg.getValue());
        assertEquals(manifest, manifestHandler.getNullableResult(manRs, "manifest"));

        // 兼容历史含未知字段和精简字段的 manifest JSONB
        when(manRs.getString("manifest"))
                .thenReturn("{\"name\":\"Legacy Skill\",\"extra_field\":true}");
        SkillManifest legacyManifest = manifestHandler.getNullableResult(manRs, "manifest");
        assertEquals(1, legacyManifest.version());
        assertEquals("Legacy Skill", legacyManifest.name());
        assertEquals("", legacyManifest.description());
        assertEquals(List.of(), legacyManifest.scripts());
        assertEquals(List.of(), legacyManifest.files());
    }
}
