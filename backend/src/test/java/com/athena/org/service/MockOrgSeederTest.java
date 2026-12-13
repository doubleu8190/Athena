package com.athena.org.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.AthenaProperties;
import com.athena.org.OrgPostgresTestSupport;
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
    void run_seedsFiveDepartmentsSixUsersMembershipsAndTwoScopesWhenFresh() throws Exception {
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
                    assertThat(ctx.userMapper().selectCount(null)).isEqualTo(6L);
                    assertThat(ctx.userDepartmentMapper().selectCount(null)).isEqualTo(6L);
                    assertThat(ctx.deptAdminScopeMapper().selectCount(null)).isEqualTo(2L);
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
                    assertThat(ctx.userMapper().selectCount(null)).isEqualTo(6L);
                    assertThat(ctx.userDepartmentMapper().selectCount(null)).isEqualTo(6L);
                    assertThat(ctx.deptAdminScopeMapper().selectCount(null)).isEqualTo(2L);
                    assertThat(ctx.userMapper().selectById("mock_super_admin").getDisplayName())
                            .isEqualTo("自定义超管");
                });
    }
}
