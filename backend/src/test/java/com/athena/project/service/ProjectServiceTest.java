package com.athena.project.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.athena.common.PatchField;
import com.athena.project.ProjectPostgresTestSupport;
import com.athena.project.model.ProjectModels.ProjectCreateRequest;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.model.ProjectModels.ProjectUpdateRequest;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProjectServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-02T14:30:00Z");

    @Test
    void updatesInstructionsAndDefaultSkillsViaExplicitMapperOnRealPostgres() throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchema(
                "proj_update",
                NOW,
                ctx -> {
                    ProjectPostgresTestSupport.seedMember(ctx, "usr_1", NOW.minusSeconds(3600));
                    ProjectResponse created =
                            ctx.projectService()
                                    .create(
                                            "usr_1",
                                            new ProjectCreateRequest(
                                                    "HRBP 运营中心",
                                                    "旧描述",
                                                    "旧指令",
                                                    List.of("skill_old")));

                    ProjectUpdateRequest req =
                            new ProjectUpdateRequest(
                                    PatchField.absent(),
                                    PatchField.absent(),
                                    PatchField.of("  纯自然语言薪酬审查指令  "),
                                    PatchField.of(List.of("skill_pkg", "skill_pkg", "skill_extra")));

                    ProjectResponse resp =
                            ctx.projectService().update("usr_1", created.id(), req);
                    assertEquals("纯自然语言薪酬审查指令", resp.instructions());
                    assertEquals(List.of("skill_pkg", "skill_extra"), resp.defaultSkillIds());
                    assertEquals(NOW, resp.updatedAt());

                    ProjectResponse reloaded = ctx.projectService().get("usr_1", created.id());
                    assertEquals("HRBP 运营中心", reloaded.name());
                    assertEquals("旧描述", reloaded.description());
                    assertEquals("纯自然语言薪酬审查指令", reloaded.instructions());
                    assertEquals(List.of("skill_pkg", "skill_extra"), reloaded.defaultSkillIds());
                });
    }

    @Test
    void partialUpdatePreservesExistingDefaultSkillsAndAllowsClearingDescription()
            throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchema(
                "proj_partial",
                NOW,
                ctx -> {
                    ProjectPostgresTestSupport.seedMember(ctx, "usr_1", NOW.minusSeconds(3600));
                    ProjectResponse created =
                            ctx.projectService()
                                    .create(
                                            "usr_1",
                                            new ProjectCreateRequest(
                                                    "HRBP 运营中心",
                                                    "旧描述",
                                                    "旧指令",
                                                    List.of("skill_old")));

                    ProjectUpdateRequest req =
                            new ProjectUpdateRequest(
                                    PatchField.absent(),
                                    PatchField.cleared(),
                                    PatchField.of("更新后的自然语言指令"),
                                    PatchField.absent());

                    ProjectResponse resp =
                            ctx.projectService().update("usr_1", created.id(), req);
                    assertNull(resp.description());
                    assertEquals("更新后的自然语言指令", resp.instructions());
                    assertEquals(List.of("skill_old"), resp.defaultSkillIds());

                    ProjectResponse reloaded = ctx.projectService().get("usr_1", created.id());
                    assertNull(reloaded.description());
                    assertEquals("更新后的自然语言指令", reloaded.instructions());
                    assertEquals(List.of("skill_old"), reloaded.defaultSkillIds());
                });
    }
}
