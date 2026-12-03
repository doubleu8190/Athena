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
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.storage.ObjectStorageService;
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
                Map.of(
                        "scripts",
                        List.of(
                                Map.of(
                                        "path",
                                        "scripts/hang.py",
                                        "label",
                                        "挂起测试",
                                        "purpose",
                                        "测试超时",
                                        "parameters",
                                        Map.of("type", "object")))));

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
                Map.of(
                        "scripts",
                        List.of(
                                Map.of(
                                        "path",
                                        "scripts/hang.py",
                                        "label",
                                        "参数校验测试",
                                        "purpose",
                                        "测试脚本参数拦截",
                                        "parameters",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "month",
                                                        Map.of("type", "string", "minLength", 7)),
                                                "required",
                                                List.of("month"))))));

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
}
