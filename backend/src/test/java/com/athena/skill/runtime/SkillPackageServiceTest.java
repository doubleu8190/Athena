package com.athena.skill.runtime;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.skill.SkillIntegrationTestSupport;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SkillPackageServiceTest {

    private SkillPackageService offlineService;

    @BeforeEach
    void setUp() {
        offlineService = new SkillPackageService(new ObjectStorageService(StorageProperties.defaults()));
    }

    @Test
    void validateZipBytes_parsesValidPackageWithScriptsDependenciesAndIgnoredMetadata()
            throws Exception {
        String skillMd =
                """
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

        ValidatedSkillPackage pkg =
                offlineService.validateZipBytes(SkillIntegrationTestSupport.buildZip(files));
        assertThat(pkg.slug()).isEqualTo("data-analyzer");
        assertThat(pkg.name()).isEqualTo("Data Analyzer");
        assertThat(pkg.dependencies()).containsExactly("pandas>=2.0");
        assertThat(pkg.scripts()).hasSize(1);
        assertThat(pkg.files()).hasSize(4);
        assertThat(pkg.manifest().slug()).isEqualTo("data-analyzer");
        assertThat(pkg.manifest().scripts()).hasSize(1);
        assertThat(pkg.manifest().files()).hasSize(4);
        assertThat(offlineService.getMaxCompressionRatio()).isEqualTo(200.0);
    }

    @Test
    void validateZipBytes_respectsConfiguredCompressionRatioAndRejectsInvalidPackages()
            throws Exception {
        assertThatThrownBy(() -> offlineService.validateZipBytes(null))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_too_large");
        assertThatThrownBy(() -> offlineService.validateZipBytes(new byte[0]))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_too_large");

        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("references/a.md", "hi"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_entry_missing");

        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", "x", "evil.txt", "y"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_unsupported");

        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", "x", "bin/run.sh", "y"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_unsupported");

        Map<String, String> dup = new LinkedHashMap<>();
        dup.put("references/a.md", "1");
        dup.put("references/A.md", "2");
        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(dup)))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_path_duplicate");

        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", "No frontmatter"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_frontmatter_missing");

        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", "---\n- not_a_map\n---\nbody"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_frontmatter_invalid");

        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of(
                                                        "SKILL.md",
                                                        "---\nslug: BAD_SLUG\nname: N\ndescription: D\n---\nbody"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_slug_invalid");

        String missingScript =
                """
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
        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", missingScript))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_script_missing");

        String badSchema =
                """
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
        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", badSchema, "scripts/run.py", "x"))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_parameter_schema_invalid");

        String badDeps =
                "---\nslug: s1\nname: N\ndescription: D\ndependencies: not_a_list\n---\nbody";
        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", badDeps))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_dependencies_invalid");

        // 显式配置极低压缩比阈值触发 skill_zip_ratio_exceeded
        SkillProperties strictProps =
                TestProperties.skill()
                        .maxZipCompressionRatio(1.5)
                        .build();
        SkillPackageService strictService =
                new SkillPackageService(new ObjectStorageService(StorageProperties.defaults()), strictProps);
        assertThat(strictService.getMaxCompressionRatio()).isEqualTo(1.5);
        String repetitiveBody = "---\nslug: ratio-test\nname: N\ndescription: D\n---\n" + "A".repeat(4096);
        assertThatThrownBy(
                        () ->
                                strictService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", repetitiveBody))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_zip_ratio_exceeded");
    }

    @Test
    void validateMemberPath_andRealMinioStorageRoundTrip() throws Exception {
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

        SkillIntegrationTestSupport.withMinio(
                null,
                (storage, service) -> {
                    String key = "skills/test-pkg-" + UUID.randomUUID() + "/v1.zip";
                    byte[] data = "zip-payload-roundtrip".getBytes(StandardCharsets.UTF_8);
                    try {
                        service.uploadPackage(key, data);
                        try (InputStream in = service.openPackageStream(key)) {
                            assertThat(in.readAllBytes()).isEqualTo(data);
                        }
                        service.deletePackageQuietly(null);
                        service.deletePackageQuietly(" ");
                        service.deletePackageQuietly(key);
                        assertThatThrownBy(() -> service.openPackageStream(key))
                                .isInstanceOf(DomainException.class);
                    } finally {
                        SkillIntegrationTestSupport.deleteQuietly(storage, key);
                    }
                });
    }

    @Test
    void validateZipBytes_enforcesFileCountAndGuideLengthBoundaries() throws Exception {
        // 1. 超过 MAX_PACKAGE_FILES (500) 个文件触发 skill_package_file_count_exceeded
        Map<String, String> tooManyFiles = new LinkedHashMap<>();
        tooManyFiles.put("SKILL.md", "---\nslug: max-files\nname: N\ndescription: D\n---\n# Guide\n");
        for (int i = 0; i < com.athena.skill.model.SkillModels.MAX_PACKAGE_FILES; i++) {
            tooManyFiles.put("references/f" + i + ".txt", "ok");
        }
        assertThatThrownBy(
                        () ->
                                offlineService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(tooManyFiles)))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_package_file_count_exceeded");

        // 2. guide 超过 MAX_GUIDE_CHARACTERS (100_000) 触发 skill_guide_too_large
        String oversizedGuide =
                "---\nslug: big-guide\nname: N\ndescription: D\n---\n"
                        + "x".repeat(com.athena.skill.model.SkillModels.MAX_GUIDE_CHARACTERS + 1);
        SkillProperties relaxedRatio =
                TestProperties.skill().maxZipCompressionRatio(5000.0).build();
        SkillPackageService relaxedService =
                new SkillPackageService(
                        new ObjectStorageService(StorageProperties.defaults()), relaxedRatio);
        assertThatThrownBy(
                        () ->
                                relaxedService.validateZipBytes(
                                        SkillIntegrationTestSupport.buildZip(
                                                Map.of("SKILL.md", oversizedGuide))))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_guide_too_large");
    }
}
