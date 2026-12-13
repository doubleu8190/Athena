package com.athena.web;

import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.AthenaProperties;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.model.Authenticator;
import com.athena.security.filter.UploadAdmissionFilter;
import com.athena.security.enums.UserRole;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class WebLayerTest {

        @RestController
        static class StubController {
                @GetMapping("/api/v1/sessions")
                public String sessions() {
                        return "ok";
                }

                @GetMapping("/api/v1/admin/users")
                public String adminUsers() {
                        return "ok";
                }

                @GetMapping("/api/v1/domain-error")
                public String domainError() {
                        throw new DomainException(HttpStatus.CONFLICT, "idempotency_conflict");
                }
        }

        @Test
        void healthEndpointReturnsOk() throws Exception {
                MockMvc mvc = MockMvcBuilders.standaloneSetup(new HealthController()).build();
                mvc.perform(get("/health"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.status").value("ok"));
        }

        @Test
        void domainExceptionMapsToDetailJson() throws Exception {
                MockMvc mvc = MockMvcBuilders.standaloneSetup(new StubController())
                                .setControllerAdvice(new GlobalExceptionHandler())
                                .build();
                mvc.perform(get("/api/v1/domain-error"))
                                .andExpect(status().isConflict())
                                .andExpect(jsonPath("$.detail").value("idempotency_conflict"));
        }

        @Test
        void authPrecheckAndUploadAdmissionFiltersEnforceSecurity() throws Exception {
                StaticListableBeanFactory bf = new StaticListableBeanFactory();
                Authenticator authenticator = token -> {
                        if ("member-token".equals(token)) {
                                return new AuthContext(
                                                new AuthUser(
                                                                "usr_1",
                                                                "m@corp.com",
                                                                "Member",
                                                                UserStatus.ACTIVE,
                                                                UserRole.MEMBER,
                                                                AuthProvider.LOCAL,
                                                                null,
                                                                null,
                                                                Instant.now(),
                                                                Instant.now()),
                                                "sess_1");
                        }
                        return null;
                };
                bf.addBean("authenticator", authenticator);
                ObjectProvider<Authenticator> provider = bf.getBeanProvider(Authenticator.class);

                AuthPrecheckFilter authFilter = new AuthPrecheckFilter(provider, new AthenaProperties());
                UploadAdmissionFilter uploadFilter = new UploadAdmissionFilter();

                MockMvc mvc = MockMvcBuilders.standaloneSetup(new StubController())
                                .addFilters(authFilter, uploadFilter)
                                .build();

                // 1. 未登录访问受保护 API 返回 401
                mvc.perform(get("/api/v1/sessions"))
                                .andExpect(status().isUnauthorized())
                                .andExpect(jsonPath("$.detail").value("not_authenticated"));

                // 2. 跨站 Origin 写请求返回 403
                mvc.perform(
                                post("/api/v1/auth/login")
                                                .header("Host", "localhost:8000")
                                                .header("Origin", "https://evil.example"))
                                .andExpect(status().isForbidden())
                                .andExpect(jsonPath("$.detail").value("origin_not_allowed"));

                // 3. 普通成员访问超管接口返回 403
                mvc.perform(
                                get("/api/v1/admin/users")
                                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME,
                                                                "member-token")))
                                .andExpect(status().isForbidden())
                                .andExpect(jsonPath("$.detail").value("admin_required"));

                // 4. 超大上传请求被 UploadAdmissionFilter 拦截返回 413
                mvc.perform(
                                post("/api/v1/knowledge-bases/kb_1/documents/upload")
                                                .cookie(new Cookie(AuthPrecheckFilter.DEFAULT_COOKIE_NAME,
                                                                "member-token"))
                                                .contentType(MediaType.MULTIPART_FORM_DATA)
                                                .header("Content-Length", String.valueOf(30L * 1024L * 1024L)))
                                .andExpect(status().isPayloadTooLarge())
                                .andExpect(jsonPath("$.detail").value("document_file_too_large"));
        }
}
