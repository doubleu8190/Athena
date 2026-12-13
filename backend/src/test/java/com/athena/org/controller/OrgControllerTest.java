package com.athena.org.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.org.OrgPostgresTestSupport;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class OrgControllerTest {

    @Test
    void listDepartmentsAndUsersReturnSnakeCasePayloads() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_ctrl_list",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_root",
                            "ext_root",
                            null,
                            "集团总部",
                            "/dept_root/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_1",
                            "u@corp.com",
                            "员工1",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            "E001",
                            null,
                            null);
                    OrgPostgresTestSupport.seedUserDepartment(ctx, "usr_1", "dept_root", true);

                    MockMvc mvc = OrgPostgresTestSupport.buildMockMvc(ctx.orgService());

                    mvc.perform(
                                    get("/api/v1/admin/org/departments")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    actor))
                            .andExpect(status().isOk())
                            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                            .andExpect(jsonPath("$.items[0].id").value("dept_root"))
                            .andExpect(jsonPath("$.items[0].user_count").value(1));

                    mvc.perform(
                                    get("/api/v1/admin/org/users")
                                            .param("department_id", "dept_root")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    actor))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.items[0].employee_no").value("E001"));
                });
    }

    @Test
    void updateUserRoleStatusAndSync() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_ctrl_mut",
                OrgPostgresTestSupport.DEFAULT_NOW,
                true,
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_rd",
                            "ext_rd",
                            null,
                            "研发部",
                            "/dept_rd/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_2",
                            "u2@corp.com",
                            "主管",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            "E002",
                            null,
                            null);

                    MockMvc mvc = OrgPostgresTestSupport.buildMockMvc(ctx.orgService());

                    mvc.perform(
                                    put("/api/v1/admin/org/users/usr_2/role")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"role\":\"dept_admin\",\"managed_departments\":[{\"department_id\":\"dept_rd\",\"include_subdepartments\":true}]}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.role").value("dept_admin"))
                            .andExpect(jsonPath("$.managed_department_ids[0]").value("dept_rd"));

                    // 停用最后一位活跃超管触发 409 last_super_admin_protected
                    mvc.perform(
                                    put("/api/v1/admin/org/users/usr_super/status")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"status\":\"disabled\"}"))
                            .andExpect(status().isConflict())
                            .andExpect(jsonPath("$.detail").value("last_super_admin_protected"));

                    // 同步飞书通讯录：1 个部门、1 名在职员工
                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "[{\"open_department_id\":\"ext_rd\",\"parent_department_id\":\"0\",\"name\":\"研发部\",\"order\":1}]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(),
                            "ext_rd",
                            "[{\"union_id\":\"u_fs_1\",\"open_id\":\"o_fs_1\",\"name\":\"飞书员工\",\"enterprise_email\":\"fs1@corp.com\",\"department_ids\":[\"ext_rd\"]}]");

                    mvc.perform(
                                    post("/api/v1/admin/org/sync")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    actor))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.departments_upserted").value(1))
                            .andExpect(jsonPath("$.users_upserted").value(1))
                            .andExpect(jsonPath("$.sessions_revoked").value(0));

                    ctx.feishuServer().verify();
                });
    }
}
