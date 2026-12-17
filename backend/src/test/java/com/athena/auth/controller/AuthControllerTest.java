package com.athena.auth.controller;

import com.athena.config.TestProperties;
import com.athena.config.properties.FeishuProperties;

import static com.athena.auth.AuthPostgresTestSupport.DEFAULT_NOW;
import static com.athena.auth.AuthPostgresTestSupport.buildMvc;
import static com.athena.auth.AuthPostgresTestSupport.seedDepartment;
import static com.athena.auth.AuthPostgresTestSupport.seedUser;
import static com.athena.auth.AuthPostgresTestSupport.seedUserDepartment;
import static com.athena.auth.AuthPostgresTestSupport.withIsolatedSchemaAndFeishu;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.athena.auth.service.AuthService;
import com.athena.auth.service.LoginRateLimiter;
import com.athena.auth.service.OAuthStateStore;
import com.athena.common.TestTransactionTemplates;
import com.athena.config.AthenaProperties;
import com.athena.org.client.FeishuClient;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AuthControllerTest {

    @Test
    void providersAndFeishuAuthorizeWorkOfflineWithoutDatabase() throws Exception {
        AthenaProperties props = new AthenaProperties();
        props.setCookieSecure(false);
        props.setAuthMockEnabled(false);
        FeishuProperties feishuProps = TestProperties.feishu()
                .enabled(true)
                .appId("cli_offline")
                .appSecret("sec_offline")
                .redirectUri("http://localhost:8000/api/v1/auth/feishu/callback")
                .build();

        Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);
        AuthService authService =
                new AuthService(
                        null,
                        null,
                        null,
                        new FeishuClient(feishuProps, clock),
                        new OAuthStateStore(null, false, Duration.ofSeconds(300), clock),
                        new LoginRateLimiter(null, false, clock),
                        new Argon2PasswordHasher(),
                        props,
                        TestTransactionTemplates.passthrough(),
                        clock);
        AuthController controller = new AuthController(authService, null, props);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        MockMvc mvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                        .build();

        mvc.perform(get("/api/v1/auth/providers"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.feishu_enabled").value(true))
                .andExpect(jsonPath("$.local_login_enabled").value(true))
                .andExpect(jsonPath("$.mock_enabled").value(false));

        mvc.perform(get("/api/v1/auth/feishu/authorize").param("return_to", "/chat"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, containsString("cli_offline")));

        mvc.perform(get("/api/v1/auth/mock/users"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("auth_mock_not_enabled"));

        mvc.perform(get("/api/v1/auth/test/accounts"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("auth_mock_not_enabled"));
    }

    @Test
    void fullAuthHttpLifecycleAgainstRealPostgresAndFeishuHttpServer() throws Exception {
        String feishuUserJson =
                "{\"code\":0,\"data\":{\"union_id\":\"on_ctrl\",\"open_id\":\"ou_ctrl\","
                        + "\"name\":\"Feishu Ctrl\",\"enterprise_email\":\"feishu.ctrl@corp.com\","
                        + "\"avatar_url\":\"https://avatar.example/ctrl\","
                        + "\"employee_no\":\"E900\",\"job_title\":\"PM\"}}";

        withIsolatedSchemaAndFeishu(
                "auth_ctrl_http",
                props -> props.setAuthMockEnabled(true),
                TestProperties.feishu()
                        .enabled(true)
                        .appId("cli_http")
                        .appSecret("sec_http")
                        .redirectUri("http://localhost:8000/api/v1/auth/feishu/callback")
                        .build(),
                feishuUserJson,
                (ctx, feishu) -> {
                        String oldPass = "MyStrongPass123";
                        String hash = ctx.passwordHasher().hashPassword(oldPass);
                        seedUser(
                                ctx.jdbc(),
                                "usr_1",
                                "admin@corp.com",
                                hash,
                                "Admin",
                                UserRole.SUPER_ADMIN,
                                UserStatus.ACTIVE,
                                AuthProvider.LOCAL,
                                DEFAULT_NOW);
                        seedUser(
                                ctx.jdbc(),
                                "mock_super_admin",
                                "mock_super_admin@mock.athena.local",
                                null,
                                "系统超管",
                                UserRole.SUPER_ADMIN,
                                UserStatus.ACTIVE,
                                AuthProvider.MOCK,
                                DEFAULT_NOW);
                        seedDepartment(ctx.jdbc(), "dept_root", "ext_root", "总部", "/dept_root/", DEFAULT_NOW);
                        seedUserDepartment(ctx.jdbc(), "usr_1", "dept_root", true);

                        MockMvc mvc = buildMvc(ctx.authController(), ctx.authPrecheckFilter());

                        // 1. 本地登录签发 HttpOnly Cookie
                        MvcResult loginRes =
                                mvc.perform(
                                                post("/api/v1/auth/login")
                                                        .header("Host", "localhost:8000")
                                                        .header("Origin", "http://localhost:8000")
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .content(
                                                                "{\"email\":\"admin@corp.com\","
                                                                        + "\"password\":\"MyStrongPass123\","
                                                                        + "\"remember_me\":false}"))
                                        .andExpect(status().isOk())
                                        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("athena_session=")))
                                        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                                        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
                                        .andExpect(jsonPath("$.id").value("usr_1"))
                                        .andExpect(jsonPath("$.role").value("super_admin"))
                                        .andExpect(jsonPath("$.departments[0].id").value("dept_root"))
                                        .andReturn();

                        String sessionToken = extractCookieValue(
                                loginRes.getResponse().getHeader(HttpHeaders.SET_COOKIE),
                                "athena_session");

                        // 2. /me、PATCH /me、POST /password
                        mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("athena_session", sessionToken)))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.email").value("admin@corp.com"));

                        mvc.perform(
                                        patch("/api/v1/auth/me")
                                                .header("Host", "localhost:8000")
                                                .header("Origin", "http://localhost:8000")
                                                .cookie(new Cookie("athena_session", sessionToken))
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"display_name\":\"New Admin\"}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.display_name").value("New Admin"));

                        mvc.perform(
                                        post("/api/v1/auth/password")
                                                .header("Host", "localhost:8000")
                                                .header("Origin", "http://localhost:8000")
                                                .cookie(new Cookie("athena_session", sessionToken))
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(
                                                        "{\"current_password\":\"MyStrongPass123\","
                                                                + "\"new_password\":\"NewPass123456!\"}"))
                                .andExpect(status().isNoContent());

                        // 3. 登出返回 Max-Age=0 并吊销会话
                        mvc.perform(
                                        post("/api/v1/auth/logout")
                                                .header("Host", "localhost:8000")
                                                .header("Origin", "http://localhost:8000")
                                                .cookie(new Cookie("athena_session", sessionToken)))
                                .andExpect(status().isNoContent())
                                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));

                        mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("athena_session", sessionToken)))
                                .andExpect(status().isUnauthorized());

                        // 4. 飞书 authorize + callback 端到端跳转并签发 Cookie
                        MvcResult authzRes =
                                mvc.perform(get("/api/v1/auth/feishu/authorize").param("return_to", "/chat"))
                                        .andExpect(status().isFound())
                                        .andReturn();
                        String state = extractQueryParam(
                                authzRes.getResponse().getHeader(HttpHeaders.LOCATION), "state");

                        MvcResult cbRes =
                                mvc.perform(
                                                get("/api/v1/auth/feishu/callback")
                                                        .param("code", "code_ctrl")
                                                        .param("state", state))
                                        .andExpect(status().isFound())
                                        .andExpect(header().string(HttpHeaders.LOCATION, "/chat"))
                                        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("athena_session=")))
                                        .andReturn();
                        String feishuToken = extractCookieValue(
                                cbRes.getResponse().getHeader(HttpHeaders.SET_COOKIE),
                                "athena_session");
                        mvc.perform(get("/api/v1/auth/me").cookie(new Cookie("athena_session", feishuToken)))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.email").value("feishu.ctrl@corp.com"));

                        // 5. Mock 用户列表与登录（含 404 错误透传）
                        mvc.perform(get("/api/v1/auth/mock/users"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.items[0].id").value("mock_super_admin"));

                        mvc.perform(
                                        post("/api/v1/auth/mock/login")
                                                        .header("Host", "localhost:8000")
                                                .header("Origin", "http://localhost:8000")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"user_id\":\"unknown\"}"))
                                .andExpect(status().isNotFound())
                                .andExpect(jsonPath("$.detail").value("mock_user_not_found"));

                        mvc.perform(
                                        post("/api/v1/auth/mock/login")
                                                .header("Host", "localhost:8000")
                                                .header("Origin", "http://localhost:8000")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"user_id\":\"mock_super_admin\"}"))
                                .andExpect(status().isOk())
                                        .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("athena_session=")))
                                        .andExpect(jsonPath("$.id").value("mock_super_admin"));

                        mvc.perform(get("/api/v1/auth/test/accounts"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.items.length()").value(3))
                                .andExpect(jsonPath("$.items[*].id").value(hasItem("usr_1")))
                                .andExpect(jsonPath("$.items[*].id").value(hasItem("mock_super_admin")));

                        mvc.perform(
                                        post("/api/v1/auth/test/login")
                                                .header("Host", "localhost:8000")
                                                .header("Origin", "http://localhost:8000")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"user_id\":\"usr_1\"}"))
                                .andExpect(status().isOk())
                                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("athena_session=")))
                                .andExpect(jsonPath("$.id").value("usr_1"));
                });
    }

    private static String extractCookieValue(String setCookieHeader, String cookieName) {
        assertThat(setCookieHeader).isNotNull();
        String prefix = cookieName + "=";
        int start = setCookieHeader.indexOf(prefix);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int valueStart = start + prefix.length();
        int semi = setCookieHeader.indexOf(';', valueStart);
        String token = semi >= 0
                ? setCookieHeader.substring(valueStart, semi)
                : setCookieHeader.substring(valueStart);
        assertThat(token).isNotBlank();
        return token;
    }

    private static String extractQueryParam(String url, String key) {
        assertThat(url).isNotNull();
        String query = URI.create(url).getRawQuery();
        assertThat(query).isNotNull();
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return pair.substring(eq + 1);
            }
        }
        throw new AssertionError("Missing query param " + key + " in " + url);
    }
}
