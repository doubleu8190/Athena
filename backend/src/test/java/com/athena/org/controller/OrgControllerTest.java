package com.athena.org.controller;



import com.athena.security.enums.AuthProvider;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.UserStatus;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.DepartmentResponse;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.org.service.OrgService;

class OrgControllerTest {

    private OrgService orgService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        orgService = mock(OrgService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        OrgController controller = new OrgController(orgService);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private static AuthContext superAdminContext() {
        return new AuthContext(
                new AuthUser(
                        "usr_super",
                        "super@corp.com",
                        "Super",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        Instant.now(),
                        Instant.now()),
                "ses_super");
    }

    @Test
    void listDepartmentsAndUsersReturnSnakeCasePayloads() throws Exception {
        AuthContext actor = superAdminContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        when(orgService.listDepartments(actor, false))
                .thenReturn(new DepartmentListResponse(List.of(
                        new DepartmentResponse(
                                "dept_root",
                                "ext_root",
                                null,
                                "集团总部",
                                "/dept_root/",
                                1,
                                DepartmentStatus.ACTIVE,
                                6L,
                                now,
                                now,
                                now))));

        mvc.perform(
                        get("/api/v1/admin/org/departments")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items[0].id").value("dept_root"))
                .andExpect(jsonPath("$.items[0].user_count").value(6));

        when(orgService.listUsers(actor, "dept_root", true, null, null, null, 1, 20))
                .thenReturn(new OrgUserListResponse(
                        List.of(new OrgUserResponse(
                                "usr_1",
                                "u@corp.com",
                                "员工1",
                                UserRole.MEMBER,
                                UserStatus.ACTIVE,
                                AuthProvider.LOCAL,
                                "E001",
                                "工程师",
                                null,
                                null,
                                now,
                                now,
                                List.of(),
                                List.of(),
                                List.of())),
                        1L,
                        1,
                        20));

        mvc.perform(
                        get("/api/v1/admin/org/users")
                                .param("department_id", "dept_root")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].employee_no").value("E001"));
    }

    @Test
    void updateUserRoleStatusAndSync() throws Exception {
        AuthContext actor = superAdminContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        OrgUserResponse updatedUser = new OrgUserResponse(
                "usr_2",
                "u2@corp.com",
                "主管",
                UserRole.DEPT_ADMIN,
                UserStatus.ACTIVE,
                AuthProvider.LOCAL,
                null,
                null,
                null,
                null,
                now,
                now,
                List.of(),
                List.of(),
                List.of("dept_rd"));
        when(orgService.updateUserRole(eq(actor), eq("usr_2"), eq(UserRole.DEPT_ADMIN), any()))
                .thenReturn(updatedUser);

        mvc.perform(
                        put("/api/v1/admin/org/users/usr_2/role")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"role\":\"dept_admin\",\"managed_departments\":[{\"department_id\":\"dept_rd\",\"include_subdepartments\":true}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("dept_admin"))
                .andExpect(jsonPath("$.managed_department_ids[0]").value("dept_rd"));

        when(orgService.updateUserStatus(actor, "usr_super", UserStatus.DISABLED))
                .thenThrow(new DomainException(HttpStatus.CONFLICT, "last_super_admin_protected"));

        mvc.perform(
                        put("/api/v1/admin/org/users/usr_super/status")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"status\":\"disabled\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("last_super_admin_protected"));

        when(orgService.syncFromFeishu(actor))
                .thenReturn(new FeishuSyncResponse(5, 0, 12, 1, 2, now));

        mvc.perform(
                        post("/api/v1/admin/org/sync")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.departments_upserted").value(5))
                .andExpect(jsonPath("$.sessions_revoked").value(2));
    }
}
