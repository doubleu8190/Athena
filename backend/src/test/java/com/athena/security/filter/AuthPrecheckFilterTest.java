package com.athena.security.filter;


import com.athena.org.enums.AuthProvider;
import com.athena.org.enums.UserStatus;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.AthenaProperties;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.model.Authenticator;
import com.athena.security.enums.UserRole;

class AuthPrecheckFilterTest {

    @RestController
    static class TestController {
        @GetMapping("/api/v1/me/preferences")
        public String mePreferences() {
            return "ok";
        }

        @GetMapping("/api/v1/admin/org/users")
        public String adminOrgUsers() {
            return "ok";
        }

        @GetMapping("/api/v1/admin/skills")
        public String adminSkills() {
            return "ok";
        }

        @PostMapping("/api/v1/auth/login")
        public String login() {
            return "ok";
        }
    }

    private MockMvc buildMvc(Authenticator authenticator) {
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("authenticator", authenticator);
        ObjectProvider<Authenticator> provider = bf.getBeanProvider(Authenticator.class);
        AuthPrecheckFilter filter = new AuthPrecheckFilter(provider, new AthenaProperties());
        return MockMvcBuilders.standaloneSetup(new TestController()).addFilters(filter).build();
    }

    private static AuthContext authContext(UserRole role) {
        return new AuthContext(
                new AuthUser(
                        "usr_1",
                        "u@corp.com",
                        "User",
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        Instant.now(),
                        Instant.now()),
                "ses_1");
    }

    @Test
    void rejectsCrossOriginWriteAndAllowsSameOriginPublicAuth() throws Exception {
        MockMvc mvc = buildMvc(token -> null);

        mvc.perform(
                        post("/api/v1/auth/login")
                                .header("Host", "localhost:8000")
                                .header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("origin_not_allowed"));

        mvc.perform(
                        post("/api/v1/auth/login")
                                .header("Host", "localhost:8000")
                                .header("Origin", "http://localhost:8000"))
                .andExpect(status().isOk());
    }

    @Test
    void rejectsMissingOrInvalidCookieAndAllowsValidMember() throws Exception {
        MockMvc mvc = buildMvc(token -> "valid-member".equals(token) ? authContext(UserRole.MEMBER) : null);

        mvc.perform(get("/api/v1/me/preferences"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("not_authenticated"));

        mvc.perform(
                        get("/api/v1/me/preferences")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "bad-token")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("not_authenticated"));

        mvc.perform(
                        get("/api/v1/me/preferences")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "valid-member")))
                .andExpect(status().isOk());
    }

    @Test
    void enforcesSuperAdminOnOrgAndAllowsDeptAdminOnSkills() throws Exception {
        MockMvc mvc = buildMvc(token -> {
            if ("dept-token".equals(token)) {
                return authContext(UserRole.DEPT_ADMIN);
            }
            if ("super-token".equals(token)) {
                return authContext(UserRole.SUPER_ADMIN);
            }
            return null;
        });

        mvc.perform(
                        get("/api/v1/admin/org/users")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "dept-token")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("admin_required"));

        mvc.perform(
                        get("/api/v1/admin/skills")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "dept-token")))
                .andExpect(status().isOk());

        mvc.perform(
                        get("/api/v1/admin/org/users")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "super-token")))
                .andExpect(status().isOk());
    }

    @Test
    void returns503WhenDatabaseUnavailableDuringAuthentication() throws Exception {
        MockMvc mvc = buildMvc(token -> {
            throw new QueryTimeoutException("db down");
        });

        mvc.perform(
                        get("/api/v1/me/preferences")
                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME, "any")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("database_unavailable"));
    }
}
