package com.athena.security.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.auth.controller.AuthController;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.model.AuthModels;
import com.athena.auth.service.AuthService;
import com.athena.auth.service.AuthSessionPortAdapter;
import com.athena.auth.service.LoginRateLimiter;
import com.athena.auth.service.OAuthStateStore;
import com.athena.security.model.AuthSessionPort;
import com.athena.config.AthenaProperties;
import com.athena.config.properties.FeishuProperties;
import com.athena.org.client.FeishuClient;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.security.enums.UserRole;
import com.athena.security.model.Authenticator;
import com.athena.web.GlobalExceptionHandler;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 真实 PostgreSQL + 真实 AuthService + AuthController + AuthPrecheckFilter 端到端集成测试。
 *
 * <p>验证自定义 Cookie 名称下的完整生命周期：登录签发 -> 受保护请求认证与角色预检 -> 登出清除 Cookie -> 会话撤销生效。
 */
class AuthPrecheckFilterPostgresIntegrationTest {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String CUSTOM_COOKIE_NAME = "custom_athena_sid";
    private static final Instant NOW = Instant.parse("2026-12-13T08:00:00Z");

    @RestController
    static class ProtectedRoutesController {
        @GetMapping("/api/v1/admin/skills")
        public String adminSkills() {
            return "ok";
        }

        @GetMapping("/api/v1/admin/users")
        public String adminUsers() {
            return "ok";
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class AuthIntegrationConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
            return new TransactionTemplate(txManager);
        }

        @Bean
        Argon2PasswordHasher passwordHasher() {
            return new Argon2PasswordHasher();
        }

        @Bean
        FeishuClient feishuClient(Clock clock) {
            return new FeishuClient(FeishuProperties.defaults(), clock);
        }

        @Bean
        OAuthStateStore oauthStateStore(
                ObjectProvider<StringRedisTemplate> redisProvider,
                AthenaProperties properties,
                Clock clock) {
            return new OAuthStateStore(redisProvider, properties, clock);
        }

        @Bean
        LoginRateLimiter loginRateLimiter(
                ObjectProvider<StringRedisTemplate> redisProvider,
                AthenaProperties properties,
                Clock clock) {
            return new LoginRateLimiter(redisProvider, properties, clock);
        }

        @Bean
        AuthSessionPort authSessionPort(AuthSessionMapper authSessionMapper) {
            return new AuthSessionPortAdapter(authSessionMapper);
        }

        @Bean
        OrgService orgService(
                UserMapper userMapper,
                DepartmentMapper departmentMapper,
                UserDepartmentMapper userDepartmentMapper,
                DeptAdminScopeMapper deptAdminScopeMapper,
                AuthSessionPort authSessionPort,
                FeishuClient feishuClient,
                TransactionTemplate transactionTemplate,
                Clock clock) {
            return new OrgService(
                    userMapper,
                    departmentMapper,
                    userDepartmentMapper,
                    deptAdminScopeMapper,
                    authSessionPort,
                    feishuClient,
                    transactionTemplate,
                    clock);
        }

        @Bean
        AuthService authService(
                UserMapper userMapper,
                AuthSessionMapper authSessionMapper,
                OrgService orgService,
                FeishuClient feishuClient,
                OAuthStateStore oauthStateStore,
                LoginRateLimiter loginRateLimiter,
                Argon2PasswordHasher passwordHasher,
                AthenaProperties properties,
                TransactionTemplate transactionTemplate,
                Clock clock) {
            return new AuthService(
                    userMapper,
                    authSessionMapper,
                    orgService,
                    feishuClient,
                    oauthStateStore,
                    loginRateLimiter,
                    passwordHasher,
                    properties,
                    transactionTemplate,
                    clock);
        }

        @Bean
        AuthController authController(
                AuthService authService, OrgService orgService, AthenaProperties properties) {
            return new AuthController(authService, orgService, properties);
        }

        @Bean
        AuthPrecheckFilter authPrecheckFilter(
                ObjectProvider<Authenticator> authenticatorProvider, AthenaProperties properties) {
            return new AuthPrecheckFilter(authenticatorProvider, properties);
        }
    }

    @Test
    void customCookieEndToEnd_loginProtectedRequestRolePrecheckLogoutAndRevocation()
            throws Exception {
        withIsolatedSchema(
                "sec_auth_flow",
                ctx -> {
                    String password = "StrongPassword!2026";
                    String passwordHash = ctx.passwordHasher().hashPassword(password);
                    seedLocalUser(ctx.jdbc(), "usr_member", "member@corp.com", "Member",
                            UserRole.MEMBER, passwordHash);
                    seedLocalUser(ctx.jdbc(), "usr_dept", "dept@corp.com", "Dept Admin",
                            UserRole.DEPT_ADMIN, passwordHash);
                    seedLocalUser(ctx.jdbc(), "usr_super", "super@corp.com", "Super Admin",
                            UserRole.SUPER_ADMIN, passwordHash);

                    MockMvc mvc = buildMvc(ctx.authController(), ctx.authPrecheckFilter());

                    // 1. 登录签发自定义名称 Cookie，并在 PostgreSQL 持久化未撤销会话
                    String memberToken = loginAndExtractCustomCookie(
                            mvc, "member@corp.com", password, "usr_member");
                    assertSessionState(ctx.jdbc(), memberToken, false);

                    // 2. 使用默认 Cookie 名访问受保护接口应被拒绝（401），证明过滤器按配置名读取
                    mvc.perform(
                                    get("/api/v1/auth/me")
                                            .cookie(new Cookie("athena_session", memberToken)))
                            .andExpect(status().isUnauthorized())
                            .andExpect(jsonPath("$.detail").value("not_authenticated"));

                    // 3. 使用自定义 Cookie 名访问受保护接口通过真实 AuthService + PostgreSQL 鉴权
                    mvc.perform(
                                    get("/api/v1/auth/me")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, memberToken)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value("usr_member"))
                            .andExpect(jsonPath("$.email").value("member@corp.com"))
                            .andExpect(jsonPath("$.role").value("member"));

                    // 4. 基于真实数据库会话的角色预检：MEMBER 禁止访问技能管理，DEPT_ADMIN 可访问技能管理但禁止访问用户管理，SUPER_ADMIN 均可访问
                    mvc.perform(
                                    get("/api/v1/admin/skills")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, memberToken)))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.detail").value("admin_required"));

                    String deptToken = loginAndExtractCustomCookie(
                            mvc, "dept@corp.com", password, "usr_dept");
                    mvc.perform(
                                    get("/api/v1/admin/skills")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, deptToken)))
                            .andExpect(status().isOk());
                    mvc.perform(
                                    get("/api/v1/admin/users")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, deptToken)))
                            .andExpect(status().isForbidden())
                            .andExpect(jsonPath("$.detail").value("admin_required"));

                    String superToken = loginAndExtractCustomCookie(
                            mvc, "super@corp.com", password, "usr_super");
                    mvc.perform(
                                    get("/api/v1/admin/users")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, superToken)))
                            .andExpect(status().isOk());

                    // 5. 登出返回自定义名称清除 Cookie（Max-Age=0），并在 PostgreSQL 中撤销会话
                    mvc.perform(
                                    post("/api/v1/auth/logout")
                                            .header("Host", "localhost:8000")
                                            .header("Origin", "http://localhost:8000")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, memberToken)))
                            .andExpect(status().isNoContent())
                            .andExpect(
                                    header().string(
                                            HttpHeaders.SET_COOKIE,
                                            containsString(CUSTOM_COOKIE_NAME + "=")))
                            .andExpect(
                                    header().string(
                                            HttpHeaders.SET_COOKIE,
                                            containsString("Max-Age=0")))
                            .andExpect(
                                    header().string(
                                            HttpHeaders.SET_COOKIE,
                                            containsString("HttpOnly")))
                            .andExpect(
                                    header().string(
                                            HttpHeaders.SET_COOKIE,
                                            not(containsString("athena_session="))));

                    assertSessionState(ctx.jdbc(), memberToken, true);

                    // 6. 登出后重放同一自定义 Cookie 必须返回 401
                    mvc.perform(
                                    get("/api/v1/auth/me")
                                            .cookie(new Cookie(CUSTOM_COOKIE_NAME, memberToken)))
                            .andExpect(status().isUnauthorized())
                            .andExpect(jsonPath("$.detail").value("not_authenticated"));
                });
    }

    private static String loginAndExtractCustomCookie(
            MockMvc mvc, String email, String password, String expectedUserId) throws Exception {
        MvcResult result =
                mvc.perform(
                                post("/api/v1/auth/login")
                                        .header("Host", "localhost:8000")
                                        .header("Origin", "http://localhost:8000")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"email\":\""
                                                        + email
                                                        + "\",\"password\":\""
                                                        + password
                                                        + "\",\"remember_me\":false}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.id").value(expectedUserId))
                        .andExpect(
                                header().string(
                                        HttpHeaders.SET_COOKIE,
                                        containsString(CUSTOM_COOKIE_NAME + "=")))
                        .andExpect(
                                header().string(
                                        HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                        .andExpect(
                                header().string(
                                        HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
                        .andExpect(
                                header().string(
                                        HttpHeaders.SET_COOKIE,
                                        not(containsString("athena_session="))))
                        .andReturn();

        String setCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        String prefix = CUSTOM_COOKIE_NAME + "=";
        int start = setCookie.indexOf(prefix);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int valueStart = start + prefix.length();
        int semi = setCookie.indexOf(';', valueStart);
        String token = semi >= 0 ? setCookie.substring(valueStart, semi) : setCookie.substring(valueStart);
        assertThat(token).isNotBlank();
        return token;
    }

    private static void assertSessionState(
            JdbcTemplate jdbc, String rawToken, boolean expectedRevoked) {
        String tokenHash = AuthModels.sha256Hex(rawToken);
        Integer total =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM auth_sessions WHERE token_sha256 = ?",
                        Integer.class,
                        tokenHash);
        assertThat(total).isEqualTo(1);
        Timestamp revokedAt =
                jdbc.queryForObject(
                        "SELECT revoked_at FROM auth_sessions WHERE token_sha256 = ?",
                        Timestamp.class,
                        tokenHash);
        if (expectedRevoked) {
            assertThat(revokedAt).isNotNull();
        } else {
            assertThat(revokedAt).isNull();
        }
    }

    private static void seedLocalUser(
            JdbcTemplate jdbc,
            String id,
            String email,
            String displayName,
            UserRole role,
            String passwordHash) {
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'active', ?, 'local', ?, ?)",
                id,
                email,
                passwordHash,
                displayName,
                role.value(),
                Timestamp.from(NOW),
                Timestamp.from(NOW));
    }

    private static MockMvc buildMvc(AuthController authController, AuthPrecheckFilter filter) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        return MockMvcBuilders.standaloneSetup(authController, new ProtectedRoutesController())
                .addFilters(filter)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private record PgAuthContext(
            JdbcTemplate jdbc,
            Argon2PasswordHasher passwordHasher,
            AuthController authController,
            AuthPrecheckFilter authPrecheckFilter) {}

    @FunctionalInterface
    private interface PgAuthAction {
        void run(PgAuthContext ctx) throws Exception;
    }

    private static void withIsolatedSchema(String prefix, PgAuthAction action) throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        if (!ensurePostgresReachable(baseUrl, user, pass)) {
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(baseUrl, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = baseUrl.contains("?") ? "&" : "?";
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    baseUrl + sep + "currentSchema=" + schema + ",public", user, pass);
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
            configuration.addMapper(UserMapper.class);
            configuration.addMapper(AuthSessionMapper.class);
            configuration.addMapper(DepartmentMapper.class);
            configuration.addMapper(UserDepartmentMapper.class);
            configuration.addMapper(DeptAdminScopeMapper.class);

            MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
            interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));

            MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(ds);
            factoryBean.setConfiguration(configuration);
            factoryBean.setPlugins(interceptor);
            GlobalConfig globalConfig = new GlobalConfig();
            GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
            dbConfig.setIdType(IdType.INPUT);
            globalConfig.setDbConfig(dbConfig);
            factoryBean.setGlobalConfig(globalConfig);

            SqlSessionFactory factory = Objects.requireNonNull(factoryBean.getObject());
            SqlSessionTemplate sqlSession = new SqlSessionTemplate(factory);

            AthenaProperties properties = new AthenaProperties();
            properties.setEnv("development");
            properties.setCookieSecure(false);
            properties.setSessionCookieName(CUSTOM_COOKIE_NAME);
            Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(AthenaProperties.class, () -> properties);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
                appCtx.registerBean(
                        AuthSessionMapper.class,
                        () -> sqlSession.getMapper(AuthSessionMapper.class));
                appCtx.registerBean(
                        DepartmentMapper.class,
                        () -> sqlSession.getMapper(DepartmentMapper.class));
                appCtx.registerBean(
                        UserDepartmentMapper.class,
                        () -> sqlSession.getMapper(UserDepartmentMapper.class));
                appCtx.registerBean(
                        DeptAdminScopeMapper.class,
                        () -> sqlSession.getMapper(DeptAdminScopeMapper.class));
                appCtx.register(AuthIntegrationConfig.class);
                appCtx.refresh();

                PgAuthContext ctx =
                        new PgAuthContext(
                                jdbc,
                                appCtx.getBean(Argon2PasswordHasher.class),
                                appCtx.getBean(AuthController.class),
                                appCtx.getBean(AuthPrecheckFilter.class));
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static boolean ensurePostgresReachable(String url, String user, String pass) {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pass);
        props.setProperty("connectTimeout", "2");
        props.setProperty("loginTimeout", "2");
        try (Connection ignored = DriverManager.getConnection(url, props)) {
            return true;
        } catch (SQLException e) {
            if (isPostgresRequired()) {
                fail(
                        "PostgreSQL is required for integration tests ("
                                + url
                                + "): "
                                + e.getMessage(),
                        e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }

    private static boolean isPostgresRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
