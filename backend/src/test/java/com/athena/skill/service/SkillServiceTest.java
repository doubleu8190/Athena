package com.athena.skill.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.SkillProperties;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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

    @Test
    void packageImport_uploadsOutsideTransactionAndCompensatesOnPersistenceFailure() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_imp_otx",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_imp_otx", UserRole.SUPER_ADMIN, now);
                    RecordingPackageService recordingPackageService =
                            new RecordingPackageService(ctx.objectStorageService());
                    SkillService service =
                            new SkillService(
                                    ctx.skillMapper(),
                                    ctx.versionMapper(),
                                    ctx.markdownParser(),
                                    ctx.accessPolicyService(),
                                    new SkillPackageImportService(
                                            ctx.skillMapper(),
                                            ctx.versionMapper(),
                                            ctx.markdownParser(),
                                            recordingPackageService,
                                            ctx.accessPolicyService(),
                                            transactionTemplate(ctx)),
                                    new SkillExecutionLogService(ctx.executionMapper(), ctx.objectStorageService()));
                    byte[] zip =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            "---\nname: Outside Tx\ndescription: Desc\nslug: outside-tx\n---\nGuide"));
                    ctx.jdbc()
                            .execute(
                                    "CREATE OR REPLACE FUNCTION fail_skill_insert_otx()"
                                            + " RETURNS trigger AS $$ BEGIN RAISE EXCEPTION"
                                            + " 'simulated_db_failure'; END; $$ LANGUAGE plpgsql");
                    ctx.jdbc()
                            .execute(
                                    "CREATE TRIGGER trg_fail_skill_insert_otx BEFORE INSERT ON"
                                            + " skills FOR EACH ROW EXECUTE FUNCTION"
                                            + " fail_skill_insert_otx()");

                    assertThatThrownBy(
                                    () ->
                                            service.importPackage(
                                                    admin,
                                                    zip,
                                                    "otx_imp_1",
                                                    "v1",
                                                    "company",
                                                    null,
                                                    List.of()))
                            .isInstanceOf(RuntimeException.class);

                    assertThat(recordingPackageService.transactionActiveOnUpload)
                            .containsExactly(false);
                    assertThat(recordingPackageService.uploadedKeys).hasSize(1);
                    assertThat(recordingPackageService.deletedKeys)
                            .containsExactlyElementsOf(recordingPackageService.uploadedKeys);
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM skills WHERE slug = ?",
                                                    Integer.class,
                                                    "outside-tx"))
                            .isEqualTo(0);
                });
    }

    @Test
    void addAdminVersion_uploadsOutsideTransactionAndCompensatesOnPersistenceFailure()
            throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_av_otx",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_av_otx", UserRole.SUPER_ADMIN, now);
                    byte[] zip =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            "---\nname: Add Version\ndescription: Desc\nslug: add-version-otx\n---\nGuide"));
                    SkillAdminDetailsResponse imported =
                            ctx.skillService()
                                    .importPackage(
                                            admin,
                                            zip,
                                            "av_otx_imp",
                                            "v1",
                                            "company",
                                            null,
                                            List.of());
                    RecordingPackageService recordingPackageService =
                            new RecordingPackageService(ctx.objectStorageService());
                    SkillService service =
                            new SkillService(
                                    ctx.skillMapper(),
                                    ctx.versionMapper(),
                                    ctx.markdownParser(),
                                    ctx.accessPolicyService(),
                                    new SkillPackageImportService(
                                            ctx.skillMapper(),
                                            ctx.versionMapper(),
                                            ctx.markdownParser(),
                                            recordingPackageService,
                                            ctx.accessPolicyService(),
                                            transactionTemplate(ctx)),
                                    new SkillExecutionLogService(ctx.executionMapper(), ctx.objectStorageService()));
                    ctx.jdbc()
                            .execute(
                                    "CREATE OR REPLACE FUNCTION fail_skill_version_insert_otx()"
                                            + " RETURNS trigger AS $$ BEGIN RAISE EXCEPTION"
                                            + " 'simulated_db_failure'; END; $$ LANGUAGE plpgsql");
                    ctx.jdbc()
                            .execute(
                                    "CREATE TRIGGER trg_fail_skill_version_insert_otx BEFORE INSERT"
                                            + " ON skill_versions FOR EACH ROW EXECUTE FUNCTION"
                                            + " fail_skill_version_insert_otx()");

                    assertThatThrownBy(
                                    () ->
                                            service.addAdminVersion(
                                                    admin,
                                                    imported.id(),
                                                    zip,
                                                    "av_otx_1",
                                                    "v2",
                                                    true))
                            .isInstanceOf(RuntimeException.class);

                    assertThat(recordingPackageService.transactionActiveOnUpload)
                            .containsExactly(false);
                    assertThat(recordingPackageService.uploadedKeys).hasSize(1);
                    assertThat(recordingPackageService.deletedKeys)
                            .containsExactlyElementsOf(recordingPackageService.uploadedKeys);
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM skill_versions WHERE"
                                                            + " skill_id = ?",
                                                    Integer.class,
                                                    imported.id()))
                            .isEqualTo(1);
                    assertThat(ctx.skillMapper().selectById(imported.id()).getVersion())
                            .isEqualTo(1);
                });
    }

    @Test
    void addAdminVersion_rejectsMismatchedFormatBeforeUpload() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_preflight",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_av_pre", UserRole.SUPER_ADMIN, now);
                    SkillAdminDetailsResponse markdown =
                            ctx.skillService()
                                    .createAdminMarkdown(
                                            admin,
                                            new com.athena.skill.model.SkillModels
                                                    .AdminSkillMarkdownCreateRequest(
                                                    "Markdown",
                                                    "Desc",
                                                    "Guide",
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null,
                                                    "markdown-preflight",
                                                    true,
                                                    false,
                                                    null),
                                            "md_preflight");
                    RecordingPackageService recordingPackageService =
                            new RecordingPackageService(ctx.objectStorageService());
                    SkillService service =
                            new SkillService(
                                    ctx.skillMapper(),
                                    ctx.versionMapper(),
                                    ctx.markdownParser(),
                                    ctx.accessPolicyService(),
                                    new SkillPackageImportService(
                                            ctx.skillMapper(),
                                            ctx.versionMapper(),
                                            ctx.markdownParser(),
                                            recordingPackageService,
                                            ctx.accessPolicyService(),
                                            transactionTemplate(ctx)),
                                    new SkillExecutionLogService(ctx.executionMapper(), ctx.objectStorageService()));
                    byte[] zip =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            "---\nname: Package\ndescription: Desc\nslug: package-preflight\n---\nGuide"));

                    assertThatThrownBy(
                                    () ->
                                            service.addAdminVersion(
                                                    admin,
                                                    markdown.id(),
                                                    zip,
                                                    "av_preflight",
                                                    "v2",
                                                    true))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_format_mismatch");
                    assertThat(recordingPackageService.uploadedKeys).isEmpty();
                    assertThat(recordingPackageService.deletedKeys).isEmpty();
                });
    }

    @Test
    void importPackage_concurrentSameKeyReturnsReplayAndCleansExtraUpload()
            throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_concurrent",
                null,
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_con_imp", UserRole.SUPER_ADMIN, now);
                    CountDownLatch bothUploaded = new CountDownLatch(2);
                    ConcurrentRecordingPackageService recordingPackageService =
                            new ConcurrentRecordingPackageService(
                                    ctx.objectStorageService(), bothUploaded);
                    SkillService service =
                            new SkillService(
                                    ctx.skillMapper(),
                                    ctx.versionMapper(),
                                    ctx.markdownParser(),
                                    ctx.accessPolicyService(),
                                    new SkillPackageImportService(
                                            ctx.skillMapper(),
                                            ctx.versionMapper(),
                                            ctx.markdownParser(),
                                            recordingPackageService,
                                            ctx.accessPolicyService(),
                                            transactionTemplate(ctx)),
                                    new SkillExecutionLogService(ctx.executionMapper(), ctx.objectStorageService()));
                    byte[] zip =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            "---\nname: Concurrent\ndescription: Desc\nslug: concurrent-import\n---\nGuide"));
                    ExecutorService executor = Executors.newFixedThreadPool(2);
                    try {
                        Future<SkillAdminDetailsResponse> first =
                                executor.submit(
                                        () ->
                                                service.importPackage(
                                                        admin,
                                                        zip,
                                                        "same_import_key",
                                                        "v1",
                                                        "company",
                                                        null,
                                                        List.of()));
                        Future<SkillAdminDetailsResponse> second =
                                executor.submit(
                                        () ->
                                                service.importPackage(
                                                        admin,
                                                        zip,
                                                        "same_import_key",
                                                        "v1",
                                                        "company",
                                                        null,
                                                        List.of()));
                        SkillAdminDetailsResponse firstResponse = first.get(30, TimeUnit.SECONDS);
                        SkillAdminDetailsResponse secondResponse = second.get(30, TimeUnit.SECONDS);
                        assertThat(secondResponse.id()).isEqualTo(firstResponse.id());
                        assertThat(recordingPackageService.uploadedKeys).hasSize(2);
                        assertThat(recordingPackageService.deletedKeys).hasSize(1);
                        assertThat(
                                        ctx.jdbc()
                                                .queryForObject(
                                                        "SELECT count(*) FROM skills WHERE slug ="
                                                                + " 'concurrent-import'",
                                                        Integer.class))
                                .isEqualTo(1);
                    } finally {
                        executor.shutdownNow();
                    }
                });
    }

    private static TransactionTemplate transactionTemplate(SkillIntegrationTestSupport.SkillTestContext ctx) {
        return new TransactionTemplate(
                new DataSourceTransactionManager(
                        Objects.requireNonNull(ctx.jdbc().getDataSource())));
    }

    private static final class RecordingPackageService extends SkillPackageService {
        private final List<Boolean> transactionActiveOnUpload = new ArrayList<>();
        private final List<String> uploadedKeys = new ArrayList<>();
        private final List<String> deletedKeys = new ArrayList<>();

        private RecordingPackageService(ObjectStorageService objectStorageService) {
            super(objectStorageService, SkillProperties.defaults());
        }

        @Override
        public void uploadPackage(String objectKey, byte[] zipBytes) {
            transactionActiveOnUpload.add(
                    TransactionSynchronizationManager.isActualTransactionActive());
            uploadedKeys.add(objectKey);
        }

        @Override
        public void deletePackageQuietly(String objectKey) {
            deletedKeys.add(objectKey);
        }
    }

    private static final class ConcurrentRecordingPackageService extends SkillPackageService {
        private final CountDownLatch bothUploaded;
        private final List<String> uploadedKeys = new CopyOnWriteArrayList<>();
        private final List<String> deletedKeys = new CopyOnWriteArrayList<>();

        private ConcurrentRecordingPackageService(
                ObjectStorageService objectStorageService, CountDownLatch bothUploaded) {
            super(objectStorageService, SkillProperties.defaults());
            this.bothUploaded = bothUploaded;
        }

        @Override
        public void uploadPackage(String objectKey, byte[] zipBytes) {
            uploadedKeys.add(objectKey);
            bothUploaded.countDown();
            try {
                bothUploaded.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void deletePackageQuietly(String objectKey) {
            deletedKeys.add(objectKey);
        }
    }
}
