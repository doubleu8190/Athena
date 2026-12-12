package com.athena.auth.controller;



import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.auth.model.AuthModels.AuthProvidersResponse;
import com.athena.auth.model.AuthModels.IssuedAuthResult;
import com.athena.auth.model.AuthModels.MockUserListResponse;
import com.athena.auth.model.AuthModels.MockUserResponse;
import com.athena.auth.model.AuthModels.UserDepartmentItem;
import com.athena.auth.model.AuthModels.UserOrgMembership;
import com.athena.auth.model.AuthModels.UserResponse;
import com.athena.auth.service.AuthService.FeishuCallbackResult;
import com.athena.config.AthenaProperties;
import com.athena.org.service.OrgService;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.servlet.http.Cookie;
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
import com.athena.auth.service.AuthService;

class AuthControllerTest {

    private AuthService authService;
    private OrgService orgService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        authService = mock(AuthService.class);
        orgService = mock(OrgService.class);
        AthenaProperties properties = new AthenaProperties();
        properties.setCookieSecure(false);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        AuthController controller = new AuthController(authService, orgService, properties);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private static AuthUser sampleUser() {
        return new AuthUser(
                "usr_1",
                "admin@corp.com",
                "Admin",
                UserStatus.ACTIVE,
                UserRole.SUPER_ADMIN,
                AuthProvider.LOCAL,
                null,
                "CTO",
                Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-01-01T00:00:00Z"));
    }

    private static UserResponse sampleUserResponse() {
        return new UserResponse(
                "usr_1",
                "admin@corp.com",
                "Admin",
                Instant.parse("2026-01-01T00:00:00Z"),
                UserRole.SUPER_ADMIN,
                AuthProvider.LOCAL,
                null,
                "CTO",
                null,
                List.of(new UserDepartmentItem("dept_root", "总部", "/dept_root/", true)),
                List.of());
    }

    @Test
    void providersEndpointReturnsCapabilities() throws Exception {
        when(authService.getProviders()).thenReturn(new AuthProvidersResponse(true, true, false));

        mvc.perform(get("/api/v1/auth/providers"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.feishu_enabled").value(true))
                .andExpect(jsonPath("$.local_login_enabled").value(true))
                .andExpect(jsonPath("$.mock_enabled").value(false));
    }

    @Test
    void loginSetsHttpOnlySessionCookieAndReturnsUser() throws Exception {
        AuthUser user = sampleUser();
        IssuedAuthResult issued = new IssuedAuthResult(
                user, "raw-token-123", Instant.now().plusSeconds(604800), 604800);
        UserOrgMembership membership = new UserOrgMembership(
                List.of(new UserDepartmentItem("dept_root", "总部", "/dept_root/", true)),
                List.of());
        when(authService.login(eq("admin@corp.com"), eq("MyStrongPass123"), eq(false), any()))
                .thenReturn(issued);
        when(orgService.getUserOrgMembership("usr_1")).thenReturn(membership);
        when(authService.toUserResponse(user, membership)).thenReturn(sampleUserResponse());

        mvc.perform(
                        post("/api/v1/auth/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"email\":\"admin@corp.com\",\"password\":\"MyStrongPass123\",\"remember_me\":false}"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("athena_session=raw-token-123")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
                .andExpect(jsonPath("$.id").value("usr_1"))
                .andExpect(jsonPath("$.role").value("super_admin"));
    }

    @Test
    void feishuAuthorizeAndCallbackRedirectProperly() throws Exception {
        when(authService.buildFeishuAuthorizeUrl("/chat"))
                .thenReturn("https://open.feishu.cn/open-apis/authen/v1/authorize?state=s1");

        mvc.perform(get("/api/v1/auth/feishu/authorize").param("return_to", "/chat"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, containsString("open.feishu.cn")));

        AuthUser user = sampleUser();
        IssuedAuthResult issued = new IssuedAuthResult(
                user, "sso-token", Instant.now().plusSeconds(604800), 604800);
        when(authService.handleFeishuCallback("code1", "state1"))
                .thenReturn(new FeishuCallbackResult(issued, "/chat"));

        mvc.perform(get("/api/v1/auth/feishu/callback").param("code", "code1").param("state", "state1"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "/chat"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("athena_session=sso-token")));
    }

    @Test
    void logoutMeUpdateMeAndChangePassword() throws Exception {
        AuthContext ctx = new AuthContext(sampleUser(), "ses_1");
        when(authService.getMe(ctx)).thenReturn(sampleUserResponse());
        when(authService.updateMe(ctx, "New Admin")).thenReturn(sampleUserResponse());

        mvc.perform(
                        post("/api/v1/auth/logout")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "tok-1")))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
        verify(authService).logout("tok-1");

        mvc.perform(
                        get("/api/v1/auth/me")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("admin@corp.com"));

        mvc.perform(
                        patch("/api/v1/auth/me")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"display_name\":\"New Admin\"}"))
                .andExpect(status().isOk());

        mvc.perform(
                        post("/api/v1/auth/password")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"current_password\":\"OldPass123456\",\"new_password\":\"NewPass123456\"}"))
                .andExpect(status().isNoContent());
        verify(authService).changePassword(ctx, "OldPass123456", "NewPass123456");
    }

    @Test
    void mockEndpointsWorkAndPropagateDisabledConflict() throws Exception {
        when(authService.listMockUsers())
                .thenReturn(new MockUserListResponse(List.of(
                        new MockUserResponse(
                                "mock_super_admin",
                                "系统超管",
                                "mock_super_admin@mock.athena.local",
                                UserRole.SUPER_ADMIN,
                                "MOCK001",
                                "系统超级管理员",
                                null,
                                List.of(),
                                List.of()))));

        mvc.perform(get("/api/v1/auth/mock/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value("mock_super_admin"));

        when(authService.mockLogin("unknown"))
                .thenThrow(new DomainException(HttpStatus.NOT_FOUND, "mock_user_not_found"));

        mvc.perform(
                        post("/api/v1/auth/mock/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"user_id\":\"unknown\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("mock_user_not_found"));
    }
}
