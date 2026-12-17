package com.athena.skill.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.StorageProperties;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.skill.SkillIntegrationTestSupport;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.skill.runtime.SkillPackageService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.athena.skill.entity.SkillVersionEntity;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SkillServiceTest {

    @Test
    void packageServiceBlocksZipSlipPathTraversal() throws Exception {
        SkillPackageService packageService =
                new SkillPackageService(new ObjectStorageService(StorageProperties.defaults()));
        byte[] maliciousZip =
                SkillIntegrationTestSupport.buildZip(
                        Map.of(
                                "SKILL.md",
                                "---\nname: 测试\ndescription: 描述\nslug: demo-skill\n---\n指南",
                                "../../etc/passwd",
                                "root:x:0:0"));

        DomainException ex =
                assertThrows(
                        DomainException.class, () -> packageService.validateZipBytes(maliciousZip));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("skill_zip_path_invalid", ex.getCode());
    }

    @Test
    void personalSkillIsolationRevisionConflictAndDeptAdminScopeEnforcement() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_core",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext ownerAuth =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_owner", UserRole.MEMBER, now);
                    AuthContext otherAuth =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_other", UserRole.MEMBER, now);
                    AuthContext superAdmin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, now);
                    AuthContext deptAdmin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_dept_admin", UserRole.DEPT_ADMIN, now);

                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_own", "研发部", null, now);
                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_other", "财务部", null, now);
                    SkillIntegrationTestSupport.seedDeptAdminScope(
                            ctx.jdbc(), "usr_dept_admin", "dept_own", true, now);

                    // 1. 创建个人技能并在真实 PostgreSQL 中落库
                    SkillAdminDetailsResponse created =
                            ctx.personalSkillService()
                                    .createPersonal(
                                            ownerAuth,
                                            new SkillPersonalCreateRequest(
                                                    "代码审查", "辅助审查 PR", "# 审查清单\n1. 安全"),
                                            "idem-create-1");
                    assertEquals(VisibilityScope.PERSONAL, created.visibilityScope());
                    assertEquals(SkillFormat.MARKDOWN, created.format());
                    assertEquals("代码审查", created.name());
                    assertEquals(1, created.version());

                    // 2. 其他用户与超管管理端接口均不可越权访问个人技能
                    DomainException otherEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.personalSkillService()
                                                    .getPersonal(otherAuth, created.id()));
                    assertEquals(HttpStatus.NOT_FOUND, otherEx.getStatus());
                    assertEquals("skill_not_found", otherEx.getCode());

                    DomainException adminEx =
                            assertThrows(
                                    DomainException.class,
                                    () -> ctx.skillService().getAdminDetails(superAdmin, created.id()));
                    assertEquals(HttpStatus.NOT_FOUND, adminEx.getStatus());

                    // 3. 个人技能启停拒绝乐观锁版本冲突
                    DomainException conflictEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.personalSkillService()
                                                    .togglePersonal(
                                                            ownerAuth,
                                                            created.id(),
                                                            new SkillPersonalToggleRequest(false, 99)));
                    assertEquals(HttpStatus.CONFLICT, conflictEx.getStatus());
                    assertEquals("skill_revision_conflict", conflictEx.getCode());

                    // 4. 部门管理员向无权管辖的部门导入技能包被拒绝（403）
                    byte[] validZip =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            "---\nname: 财务脚本\ndescription: 对账\nslug: fin-check\n---\n指南"));
                    DomainException permEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.skillService()
                                                    .importPackage(
                                                            deptAdmin,
                                                            validZip,
                                                            "idem-1",
                                                            "v1",
                                                            "department",
                                                            "dept_other",
                                                            null));
                    assertEquals(HttpStatus.FORBIDDEN, permEx.getStatus());
                    assertEquals("permission_denied", permEx.getCode());
                });
    }

    @Test
    void getVersionEntitiesByIdsLoadsMultipleVersionsInBatch() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_batch_ver",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext ownerAuth =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_batch", UserRole.MEMBER, now);
                    SkillAdminDetailsResponse first =
                            ctx.personalSkillService()
                                    .createPersonal(
                                            ownerAuth,
                                            new SkillPersonalCreateRequest(
                                                    "技能一", "描述一", "# 指南一"),
                                            "idem-batch-1");
                    SkillAdminDetailsResponse second =
                            ctx.personalSkillService()
                                    .createPersonal(
                                            ownerAuth,
                                            new SkillPersonalCreateRequest(
                                                    "技能二", "描述二", "# 指南二"),
                                            "idem-batch-2");

                    assertEquals(Map.of(), ctx.skillService().getVersionEntitiesByIds(null));
                    assertEquals(Map.of(), ctx.skillService().getVersionEntitiesByIds(List.of()));
                    assertEquals(
                            Map.of(),
                            ctx.skillService().getVersionEntitiesByIds(Arrays.asList(null, "", "   ")));

                    Map<String, SkillVersionEntity> batch =
                            ctx.skillService()
                                    .getVersionEntitiesByIds(
                                            Arrays.asList(
                                                    first.currentVersionId(),
                                                    second.currentVersionId(),
                                                    first.currentVersionId(),
                                                    null,
                                                    "  "));
                    assertEquals(2, batch.size());
                    assertEquals("技能一", batch.get(first.currentVersionId()).getManifest().name());
                    assertEquals("技能二", batch.get(second.currentVersionId()).getManifest().name());

                    // userDirectory 内部 buildSummaries 也应通过批量查询完整返回两条技能摘要
                    assertEquals(2, ctx.skillService().userDirectory(ownerAuth).items().size());
                });
    }
}
