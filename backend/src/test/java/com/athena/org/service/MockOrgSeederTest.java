package com.athena.org.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.AthenaProperties;
import com.athena.org.OrgPostgresTestSupport;
import com.athena.org.entity.UserEntity;
import com.athena.security.enums.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

class MockOrgSeederTest {

    @Test
    void run_skipsInProductionOrWhenAuthMockDisabled() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_seed_skip",
                ctx -> {
                    AthenaProperties properties = new AthenaProperties();
                    MockOrgSeeder seeder =
                            new MockOrgSeeder(
                                    properties,
                                    ctx.departmentMapper(),
                                    ctx.userMapper(),
                                    ctx.userDepartmentMapper(),
                                    ctx.deptAdminScopeMapper());

                    properties.setEnv("production");
                    properties.setAuthMockEnabled(true);
                    seeder.run(new DefaultApplicationArguments());
                    assertThat(ctx.departmentMapper().selectCount(null)).isZero();
                    assertThat(ctx.userMapper().selectCount(null)).isZero();

                    properties.setEnv("development");
                    properties.setAuthMockEnabled(false);
                    seeder.run(new DefaultApplicationArguments());
                    assertThat(ctx.departmentMapper().selectCount(null)).isZero();
                    assertThat(ctx.userMapper().selectCount(null)).isZero();
                });
    }

    @Test
    void run_seedsFiveDepartmentsEighteenUsersMembershipsAndTwoScopesWhenFresh() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_seed_fresh",
                ctx -> {
                    AthenaProperties properties = new AthenaProperties();
                    properties.setEnv("development");
                    properties.setAuthMockEnabled(true);
                    MockOrgSeeder seeder =
                            new MockOrgSeeder(
                                    properties,
                                    ctx.departmentMapper(),
                                    ctx.userMapper(),
                                    ctx.userDepartmentMapper(),
                                    ctx.deptAdminScopeMapper());

                    seeder.run(new DefaultApplicationArguments());

                    assertThat(ctx.departmentMapper().selectCount(null)).isEqualTo(5L);
                    assertThat(ctx.userMapper().selectCount(null)).isEqualTo(24L);
                    assertThat(ctx.userDepartmentMapper().selectCount(null)).isEqualTo(24L);
                    assertThat(ctx.deptAdminScopeMapper().selectCount(null)).isEqualTo(2L);
                    assertThat(ctx.userMapper().selectList(null))
                            .extracting(UserEntity::getRole)
                            .contains(UserRole.values());
                    assertThat(ctx.userMapper().selectList(null))
                            .extracting(UserEntity::getEmployeeNo)
                            .contains(
                                    "U9001", "U9002", "U9003", "U9004", "U9005",
                                    "U9006", "U9009", "U9010", "U9011", "U9012",
                                    "P9001", "P9002", "P9003", "P9004",
                                    "P9005", "P9007", "P9008", "P9009");
                });
    }

    @Test
    void seed_isIdempotentWhenEntitiesAlreadyExist() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_seed_idem",
                ctx -> {
                    AthenaProperties properties = new AthenaProperties();
                    properties.setEnv("development");
                    properties.setAuthMockEnabled(true);
                    MockOrgSeeder seeder =
                            new MockOrgSeeder(
                                    properties,
                                    ctx.departmentMapper(),
                                    ctx.userMapper(),
                                    ctx.userDepartmentMapper(),
                                    ctx.deptAdminScopeMapper());

                    seeder.seed();
                    // 修改已有用户名称后再次执行 seed，不应覆盖自定义变更或新增重复记录
                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET display_name = '自定义超管' WHERE id ="
                                            + " 'mock_super_admin'");
                    seeder.seed();

                    assertThat(ctx.departmentMapper().selectCount(null)).isEqualTo(5L);
                    assertThat(ctx.userMapper().selectCount(null)).isEqualTo(24L);
                    assertThat(ctx.userDepartmentMapper().selectCount(null)).isEqualTo(24L);
                    assertThat(ctx.deptAdminScopeMapper().selectCount(null)).isEqualTo(2L);
                    assertThat(ctx.userMapper().selectById("mock_super_admin").getDisplayName())
                            .isEqualTo("自定义超管");
                });
    }
}
