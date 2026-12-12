package com.athena.skill.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SkillPackageServiceTest {

    private ObjectStorageService storage;
    private SkillPackageService service;

    @BeforeEach
    void setUp() {
        storage = mock(ObjectStorageService.class);
        service = new SkillPackageService(storage);
    }

    private static byte[] buildZip(Map<String, String> entries) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                if (!e.getKey().endsWith("/")) {
                    zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                }
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    @Test
    void validateZipBytes_parsesValidPackageWithScriptsDependenciesAndIgnoredMetadata() throws Exception {
        String skillMd = """
                \uFEFF---
                slug: data-analyzer
                name: Data Analyzer
                description: Analyzes CSV datasets
                dependencies:
                  - pandas>=2.0
                scripts:
                  - path: scripts/run.py
                    label: Run Analysis
                    purpose: Executes analysis
                    parameters:
                      type: object
                      properties:
                        file:
                          type: string
                ---
                # Guide
                Use `scripts/run.py`.
                """;
        Map<String, String> files = new LinkedHashMap<>();
        files.put("scripts/", "");
        files.put("SKILL.md", skillMd);
        files.put("scripts/run.py", "print('ok')\n");
        files.put("references/doc.md", "Reference doc");
        files.put("templates/out.bin", "binary");
        files.put("README.md", "ignored");
        files.put("__MACOSX/._SKILL.md", "ignored");
        files.put("scripts/.DS_Store", "ignored");

        ValidatedSkillPackage pkg = service.validateZipBytes(buildZip(files));
        assertThat(pkg.slug()).isEqualTo("data-analyzer");
        assertThat(pkg.name()).isEqualTo("Data Analyzer");
        assertThat(pkg.dependencies()).containsExactly("pandas>=2.0");
        assertThat(pkg.scripts()).hasSize(1);
        assertThat(pkg.files()).hasSize(4); // SKILL.md, scripts/run.py, references/doc.md, templates/out.bin
        assertThat(pkg.manifest().slug()).isEqualTo("data-analyzer");
        assertThat(pkg.manifest().scripts()).hasSize(1);
        assertThat(pkg.manifest().files()).hasSize(4);
    }

    @Test
    void validateZipBytes_rejectsInvalidZipsPathsFrontmatterAndScripts() throws Exception {
        assertThatThrownBy(() -> service.validateZipBytes(null))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_too_large");
        assertThatThrownBy(() -> service.validateZipBytes(new byte[0]))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_too_large");

        // Missing SKILL.md
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("references/a.md", "hi"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_entry_missing");

        // Unsupported root file
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", "x", "evil.txt", "y"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_unsupported");

        // Unsupported folder
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", "x", "bin/run.sh", "y"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_unsupported");

        // Case-insensitive duplicate path
        Map<String, String> dup = new LinkedHashMap<>();
        dup.put("references/a.md", "1");
        dup.put("references/A.md", "2");
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(dup)))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_duplicate");

        // Missing frontmatter
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", "No frontmatter"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_frontmatter_missing");

        // Invalid YAML
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", "---\n- not_a_map\n---\nbody"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_frontmatter_invalid");

        // Invalid slug
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", "---\nslug: BAD_SLUG\nname: N\ndescription: D\n---\nbody"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_slug_invalid");

        // Missing declared script file
        String missingScript = """
                ---
                slug: s1
                name: N
                description: D
                scripts:
                  - path: scripts/missing.py
                    label: Run
                    purpose: Test
                ---
                body
                """;
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", missingScript))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_script_missing");

        // Invalid parameter schema type
        String badSchema = """
                ---
                slug: s1
                name: N
                description: D
                scripts:
                  - path: scripts/run.py
                    label: Run
                    purpose: Test
                    parameters:
                      type: array
                ---
                body
                """;
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", badSchema, "scripts/run.py", "x"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_parameter_schema_invalid");

        // Invalid dependencies
        String badDeps = "---\nslug: s1\nname: N\ndescription: D\ndependencies: not_a_list\n---\nbody";
        assertThatThrownBy(() -> service.validateZipBytes(buildZip(Map.of("SKILL.md", badDeps))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_dependencies_invalid");
    }

    @Test
    void validateMemberPath_andStorageDelegates() {
        assertThat(SkillPackageService.validateMemberPath("scripts/", true)).isEqualTo("scripts");
        assertThatThrownBy(() -> SkillPackageService.validateMemberPath("/", true))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_invalid");
        assertThatThrownBy(() -> SkillPackageService.validateMemberPath("../etc/passwd", false))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_invalid");
        assertThatThrownBy(() -> SkillPackageService.validateMemberPath("a\\b", false))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SkillPackageService.validateMemberPath("a\u0000b", false))
                .isInstanceOf(DomainException.class);

        byte[] data = new byte[] {1, 2, 3};
        service.uploadPackage("skills/s1/v1.zip", data);
        verify(storage).putBytes("skills/s1/v1.zip", data, "application/zip");

        when(storage.getStream("skills/s1/v1.zip")).thenReturn(new ByteArrayInputStream(data));
        assertThat(service.openPackageStream("skills/s1/v1.zip")).isNotNull();

        service.deletePackageQuietly(null);
        service.deletePackageQuietly(" ");
        doThrow(new RuntimeException("ignore")).when(storage).delete("skills/s1/v1.zip");
        service.deletePackageQuietly("skills/s1/v1.zip");
        verify(storage).delete("skills/s1/v1.zip");
    }
}
