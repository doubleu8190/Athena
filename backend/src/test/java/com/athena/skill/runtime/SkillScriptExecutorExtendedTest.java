package com.athena.skill.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.sandbox.SandboxWorkspaceService;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillPackageResourceResponse;
import com.athena.skill.model.SkillModels.SkillScriptResponse;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SkillScriptExecutorExtendedTest {

    private static byte[] buildZip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    @Test
    void loadGuide_readResource_andExecuteScriptPaths() throws Exception {
        AthenaProperties props = new AthenaProperties();
        SkillPackageService pkgService = mock(SkillPackageService.class);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        SkillExecutionMapper execMapper = mock(SkillExecutionMapper.class);
        SandboxExecutionClient sandboxClient = mock(SandboxExecutionClient.class);
        SandboxWorkspaceService workspaceService = mock(SandboxWorkspaceService.class);

        SkillScriptExecutor autowired = new SkillScriptExecutor(
                props, pkgService, storage, execMapper, new ToolArgumentsValidator(), sandboxClient, workspaceService);
        assertThat(autowired).isNotNull();

        SkillScriptExecutor executor = new SkillScriptExecutor(
                props, pkgService, storage, execMapper, Duration.ofSeconds(10),
                new ToolArgumentsValidator(), sandboxClient, workspaceService);

        // loadSkillGuide
        assertThatThrownBy(() -> executor.loadSkillGuide(null, null))
                .isInstanceOf(DomainException.class).hasMessage("skill_not_found");
        SkillEntity skill = new SkillEntity();
        skill.setId("sk_1");
        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("sv_1");
        ver.setGuide("# Guide");
        ver.setObjectKey("skills/sk_1/pkg.zip");
        ver.setManifest(new SkillManifest(
                1,
                "sk-1",
                "Skill",
                "",
                List.of(),
                "# Guide",
                List.of(
                        new SkillScriptResponse(
                                "scripts/run.py", "Run", "p",
                                Map.of("type", "object", "required", List.of("x")))),
                List.of(
                        new SkillPackageResourceResponse("docs/readme.txt", 5L, "a", true),
                        new SkillPackageResourceResponse("bin/data.bin", 5L, "b", false))));
        assertThat(executor.loadSkillGuide(skill, ver)).isEqualTo("# Guide");

        // readSkillResource: SKILL.md, text resource, non-text, not found, missing objectKey, storage error
        assertThat(executor.readSkillResource(skill, ver, "SKILL.md")).isEqualTo("# Guide");
        assertThatThrownBy(() -> executor.readSkillResource(skill, ver, "bin/data.bin"))
                .isInstanceOf(DomainException.class).hasMessage("skill_resource_not_text");
        assertThatThrownBy(() -> executor.readSkillResource(skill, ver, "docs/missing.txt"))
                .isInstanceOf(DomainException.class).hasMessage("skill_resource_not_found");

        byte[] zipBytes = buildZip(Map.of("docs/readme.txt", "hello world".getBytes(StandardCharsets.UTF_8)));
        when(pkgService.openPackageStream("skills/sk_1/pkg.zip"))
                .thenAnswer(inv -> new ByteArrayInputStream(zipBytes));
        assertThat(executor.readSkillResource(skill, ver, "docs/readme.txt")).isEqualTo("hello world");

        byte[] emptyZip = buildZip(Map.of("other.txt", "x".getBytes(StandardCharsets.UTF_8)));
        when(pkgService.openPackageStream("skills/sk_1/pkg.zip"))
                .thenReturn(new ByteArrayInputStream(emptyZip));
        assertThatThrownBy(() -> executor.readSkillResource(skill, ver, "docs/readme.txt"))
                .isInstanceOf(DomainException.class).hasMessage("skill_resource_not_found");

        when(pkgService.openPackageStream("skills/sk_1/pkg.zip")).thenThrow(new RuntimeException("io"));
        assertThatThrownBy(() -> executor.readSkillResource(skill, ver, "docs/readme.txt"))
                .isInstanceOf(DomainException.class).hasMessage("file_storage_unavailable");

        // executeScript validation errors
        assertThatThrownBy(() -> executor.executeScript("r1", "s1", " ", skill, ver, "scripts/run.py", Map.of(), List.of()))
                .isInstanceOf(DomainException.class).hasMessage("tool_context_invalid");
        assertThatThrownBy(() -> executor.executeScript("r1", "s1", "tc1", skill, ver, "docs/readme.txt", Map.of(), List.of()))
                .isInstanceOf(DomainException.class).hasMessage("skill_script_path_invalid");
        assertThatThrownBy(() -> executor.executeScript("r1", "s1", "tc1", skill, ver, "scripts/missing.py", Map.of(), List.of()))
                .isInstanceOf(DomainException.class).hasMessage("skill_script_not_found");
        assertThatThrownBy(() -> executor.executeScript("r1", "s1", "tc1", skill, ver, "scripts/run.py", Map.of(), List.of()))
                .isInstanceOf(DomainException.class).hasMessage("tool_arguments_invalid");

        // executeScript success with artifacts + log upload
        org.mockito.Mockito.doAnswer(inv -> new ByteArrayInputStream(zipBytes))
                .when(pkgService).openPackageStream("skills/sk_1/pkg.zip");
        when(workspaceService.loadInputFiles("s1", "u1", List.of("f1"))).thenReturn(List.of());
        SandboxArtifactFile art = new SandboxArtifactFile("out.txt", "ok".getBytes(StandardCharsets.UTF_8), 2L);
        when(sandboxClient.execute(any())).thenReturn(new SandboxExecutionResult(0, false, "done output", false, List.of(art)));
        when(workspaceService.persistArtifacts(eq("s1"), eq("u1"), eq("tc1"), any()))
                .thenReturn(List.of(new SavedArtifactInfo("af_1", "out.txt", "text/plain", 2L, 0)));

        ScriptExecutionOutcome ok = executor.executeScript("r1", "s1", "tc1", skill, ver, "scripts/run.py", Map.of("x", 1), List.of("f1"), "u1");
        assertThat(ok.success()).isTrue();
        assertThat(ok.artifacts()).hasSize(1);
        verify(execMapper).insert(any(SkillExecutionEntity.class));
        verify(execMapper).updateById(any(SkillExecutionEntity.class));

        // executeScript timeout + log upload failure
        when(sandboxClient.execute(any())).thenReturn(new SandboxExecutionResult(-1, true, "partial", false, List.of()));
        doThrow(new RuntimeException("s3 err")).when(storage).putBytes(any(), any(), any());
        ScriptExecutionOutcome timedOut = executor.executeScript("r1", "s1", "tc2", skill, ver, "scripts/run.py", Map.of("x", 1), List.of(), "u1");
        assertThat(timedOut.success()).isFalse();
        assertThat(timedOut.errorCode()).isEqualTo("skill_execution_timeout");

        // executeScript DomainException(sandbox_timeout) and RuntimeException
        doThrow(new DomainException(HttpStatus.GATEWAY_TIMEOUT, "sandbox_timeout")).when(sandboxClient).execute(any());
        ScriptExecutionOutcome domTimeout = executor.executeScript("r1", "s1", "tc3", skill, ver, "scripts/run.py", Map.of("x", 1), List.of());
        assertThat(domTimeout.errorCode()).isEqualTo("skill_execution_timeout");

        doThrow(new RuntimeException("crash")).when(sandboxClient).execute(any());
        ScriptExecutionOutcome crashed = executor.executeScript("r1", "s1", "tc4", skill, ver, "scripts/run.py", Map.of("x", 1), List.of());
        assertThat(crashed.errorCode()).isEqualTo("skill_execution_failed");
    }
}
