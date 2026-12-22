package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillScriptResponse;
import com.athena.skill.service.SkillService;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.service.ToolApprovalFormatter;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SkillToolProviderTest {

    private StubSkillService skillService;
    private SkillToolProvider provider;

    @BeforeEach
    void setUp() {
        skillService = new StubSkillService();
        provider =
                new SkillToolProvider(
                        skillService,
                        null,
                        null,
                        new ToolApprovalFormatter(),
                        new ToolArgumentsValidator());
    }

    @Test
    void listTools_exposesDescriptorsProgressivelyByFormatAndScripts() {
        ToolRunView run =
                new ToolRunView("u1", "s1", 0, Set.of(), Set.of(), List.of(), null, null);
        ToolOptions options = ToolOptions.DEFAULT;

        // 1. 仅 MARKDOWN 技能：仅暴露 skill_load
        SkillEntity mdSkill = buildSkill("sk_md", "md-guide", SkillFormat.MARKDOWN, "v_md", false);
        SkillVersionEntity mdVer = buildVersion("v_md", "sk_md", "md-guide", "MD Guide", List.of());
        skillService.setFixtures(List.of(mdSkill), Map.of("v_md", mdVer));
        assertThat(provider.listTools(run, options))
                .extracting(ToolProvider.ToolDescriptor::functionName)
                .containsExactly("skill_load");

        // 2. PACKAGE 但无脚本：暴露 skill_load + skill_read_resource
        SkillEntity pkgNoScript =
                buildSkill("sk_pkg", "pkg-ref", SkillFormat.PACKAGE, "v_pkg", false);
        SkillVersionEntity pkgNoScriptVer =
                buildVersion("v_pkg", "sk_pkg", "pkg-ref", "Pkg Ref", List.of());
        skillService.setFixtures(List.of(pkgNoScript), Map.of("v_pkg", pkgNoScriptVer));
        assertThat(provider.listTools(run, options))
                .extracting(ToolProvider.ToolDescriptor::functionName)
                .containsExactly("skill_load", "skill_read_resource");

        // 3. PACKAGE 且声明脚本：暴露 skill_load + skill_read_resource + skill_execute
        SkillEntity pkgWithScript =
                buildSkill("sk_exec", "pkg-exec", SkillFormat.PACKAGE, "v_exec", true);
        SkillVersionEntity pkgWithScriptVer =
                buildVersion(
                        "v_exec",
                        "sk_exec",
                        "pkg-exec",
                        "Pkg Exec",
                        List.of(
                                new SkillScriptResponse(
                                        "scripts/run.py", "Run", "Run script", Map.of())));
        skillService.setFixtures(List.of(pkgWithScript), Map.of("v_exec", pkgWithScriptVer));
        assertThat(provider.listTools(run, options))
                .extracting(ToolProvider.ToolDescriptor::functionName)
                .containsExactly("skill_load", "skill_read_resource", "skill_execute");
    }

    @Test
    @SuppressWarnings("unchecked")
    void prepareSkillExecute_summarizesListMapParametersAndCountsHiddenKeys() {
        SkillEntity skill =
                buildSkill("sk_1", "calc-skill", SkillFormat.PACKAGE, "ver_1", true);
        SkillVersionEntity version =
                buildVersion(
                        "ver_1",
                        "sk_1",
                        "calc-skill",
                        "计算技能",
                        List.of(
                                new SkillScriptResponse(
                                        "scripts/run.py",
                                        "执行计算",
                                        "汇总参数",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "items",
                                                        Map.of("type", "array", "title", "明细列表"),
                                                        "options",
                                                        Map.of("type", "object", "title", "附加选项"),
                                                        "month",
                                                        Map.of("type", "string", "title", "月份"))))));
        version.setLabel("v2");
        version.setOrdinal(2);
        skillService.setFixtures(List.of(skill), Map.of("ver_1", version));

        ToolRunView run =
                new ToolRunView("u1", "s1", 0, Set.of(), Set.of(), List.of(), null, null);
        String argsJson =
                """
                {
                  "slug": "calc-skill",
                  "script_path": "scripts/run.py",
                  "parameters": {
                    "items": ["a", "b", "c"],
                    "options": {"mode": "fast", "dry_run": true},
                    "month": "2026-12",
                    "extra_hidden_1": "secret1",
                    "extra_hidden_2": 99
                  }
                }
                """;
        ToolExecutionContext ctx =
                new ToolExecutionContext(
                        "r1",
                        "s1",
                        "u1",
                        "call_proto_1",
                        "skill_execute",
                        argsJson,
                        "tc_rec_1",
                        ToolOptions.DEFAULT);

        PreparedToolCall prepared = provider.prepare(run, ctx, false, Set.of());
        assertThat(prepared.isValid()).isTrue();
        assertThat(prepared.requiresApproval()).isTrue();

        Map<String, Object> projection = prepared.safeSkillProjection();
        assertThat(projection.get("skill_name")).isEqualTo("计算技能");
        assertThat(projection.get("skill_version_label")).isEqualTo("v2");
        assertThat(projection.get("hidden_parameter_count")).isEqualTo(2);

        List<Map<String, Object>> summary =
                (List<Map<String, Object>>) projection.get("parameter_summary");
        assertThat(summary)
                .extracting(item -> item.get("name") + "=" + item.get("value"))
                .containsExactlyInAnyOrder(
                        "items=共 3 项",
                        "options=共 2 个字段",
                        "month=2026-12");
    }

    private static SkillEntity buildSkill(
            String id,
            String slug,
            SkillFormat format,
            String currentVersionId,
            boolean requiresApproval) {
        SkillEntity skill = new SkillEntity();
        skill.setId(id);
        skill.setSlug(slug);
        skill.setFormat(format);
        skill.setCurrentVersionId(currentVersionId);
        skill.setEnabled(true);
        skill.setScriptRequiresApproval(requiresApproval);
        return skill;
    }

    private static SkillVersionEntity buildVersion(
            String id,
            String skillId,
            String slug,
            String name,
            List<SkillScriptResponse> scripts) {
        SkillVersionEntity version = new SkillVersionEntity();
        version.setId(id);
        version.setSkillId(skillId);
        version.setManifest(
                new SkillManifest(1, slug, name, "desc", List.of(), "# Guide", scripts, List.of()));
        return version;
    }

    private static final class StubSkillService extends SkillService {
        private List<SkillEntity> skills = List.of();
        private Map<String, SkillVersionEntity> versions = Map.of();

        StubSkillService() {
            super(null, null, null, null, null, null, null, null);
        }

        void setFixtures(List<SkillEntity> skills, Map<String, SkillVersionEntity> versions) {
            this.skills = skills;
            this.versions = versions;
        }

        @Override
        public List<SkillEntity> listEnabledSkillsForUser(String userId) {
            return skills;
        }

        @Override
        public SkillVersionEntity getVersionEntity(String versionId) {
            return versions.get(versionId);
        }

        @Override
        public Map<String, SkillVersionEntity> getVersionEntitiesByIds(Collection<String> versionIds) {
            Map<String, SkillVersionEntity> result = new LinkedHashMap<>();
            for (String id : versionIds) {
                if (versions.containsKey(id)) {
                    result.put(id, versions.get(id));
                }
            }
            return result;
        }
    }
}
