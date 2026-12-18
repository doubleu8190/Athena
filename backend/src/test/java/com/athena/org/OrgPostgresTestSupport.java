package com.athena.org;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.AuthService;
import com.athena.config.properties.FeishuProperties;
import com.athena.org.client.FeishuClient;
import com.athena.org.client.FeishuClientTestFactory;
import com.athena.org.controller.OrgController;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthSessionPort;
import com.athena.security.model.AuthUser;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Plugin;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * org 模块真实 PostgreSQL 隔离 Schema + Spring 事务代理 + MockRestServiceServer 集成测试支撑类（零 Mock / 零 Proxy）。
 */
public final class OrgPostgresTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-04-01T10:00:00Z");
    public static final String FEISHU_TEST_BASE_URL = "https://open.feishu.cn";

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private OrgPostgresTestSupport() {}

    public record PgOrgContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            Clock clock,
            TransactionTemplate transactionTemplate,
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            AuthSessionMapper authSessionMapper,
            AuthSessionPort authSessionPort,
            FeishuProperties feishuProperties,
            FeishuClient feishuClient,
            MockRestServiceServer feishuServer,
            OrgService orgService,
            StatementCounter statementCounter) {}

    @FunctionalInterface
    public interface PgOrgAction {
        void run(PgOrgContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class OrgTestSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
            return new TransactionTemplate(txManager);
        }

        @Bean
        AuthSessionPort authSessionPort(AuthSessionMapper authSessionMapper) {
            return AuthService.sessionPort(authSessionMapper);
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
    }

    public static void withIsolatedSchema(String prefix, PgOrgAction action) throws Exception {
        withIsolatedSchema(prefix, DEFAULT_NOW, false, action);
    }

    public static void withIsolatedSchema(
            String prefix, Instant now, boolean feishuEnabled, PgOrgAction action)
            throws Exception {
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
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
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
            configuration.addMapper(DepartmentMapper.class);
            configuration.addMapper(UserDepartmentMapper.class);
            configuration.addMapper(DeptAdminScopeMapper.class);
            configuration.addMapper(AuthSessionMapper.class);

            MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
            interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));
            StatementCounter statementCounter = new StatementCounter();

            MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(ds);
            factoryBean.setConfiguration(configuration);
            factoryBean.setPlugins(interceptor, statementCounter);

            GlobalConfig globalConfig = new GlobalConfig();
            GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
            dbConfig.setIdType(IdType.INPUT);
            globalConfig.setDbConfig(dbConfig);
            factoryBean.setGlobalConfig(globalConfig);

            SqlSessionFactory factory = Objects.requireNonNull(factoryBean.getObject());
            SqlSessionTemplate sqlSession = new SqlSessionTemplate(factory);
            Clock clock = Clock.fixed(now, ZoneOffset.UTC);

            FeishuProperties feishuProps =
                    TestProperties.feishu()
                            .enabled(feishuEnabled)
                            .baseUrl(FEISHU_TEST_BASE_URL)
                            .pageSize(50)
                            .appId("cli_org_test")
                            .appSecret("sec_org_test")
                            .redirectUri("http://localhost:3000/auth/feishu/callback")
                            .build();

            RestClient.Builder restBuilder = RestClient.builder().baseUrl(FEISHU_TEST_BASE_URL);
            MockRestServiceServer feishuServer =
                    MockRestServiceServer.bindTo(restBuilder).ignoreExpectOrder(true).build();
            FeishuClient feishuClient =
                    FeishuClientTestFactory.create(
                            feishuProps, restBuilder.build(), FEISHU_TEST_BASE_URL, clock);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(FeishuClient.class, () -> feishuClient);
                appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
                appCtx.registerBean(
                        DepartmentMapper.class, () -> sqlSession.getMapper(DepartmentMapper.class));
                appCtx.registerBean(
                        UserDepartmentMapper.class,
                        () -> sqlSession.getMapper(UserDepartmentMapper.class));
                appCtx.registerBean(
                        DeptAdminScopeMapper.class,
                        () -> sqlSession.getMapper(DeptAdminScopeMapper.class));
                appCtx.registerBean(
                        AuthSessionMapper.class,
                        () -> sqlSession.getMapper(AuthSessionMapper.class));
                appCtx.register(OrgTestSpringConfig.class);
                appCtx.refresh();

                PgOrgContext ctx =
                        new PgOrgContext(
                                ds,
                                jdbc,
                                clock,
                                appCtx.getBean(TransactionTemplate.class),
                                appCtx.getBean(UserMapper.class),
                                appCtx.getBean(DepartmentMapper.class),
                                appCtx.getBean(UserDepartmentMapper.class),
                                appCtx.getBean(DeptAdminScopeMapper.class),
                                appCtx.getBean(AuthSessionMapper.class),
                                appCtx.getBean(AuthSessionPort.class),
                                feishuProps,
                                feishuClient,
                                feishuServer,
                                appCtx.getBean(OrgService.class),
                                statementCounter);
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static MockMvc buildMockMvc(OrgService orgService) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        OrgController controller = new OrgController(orgService);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    public static AuthContext seedActiveSuperAdmin(
            PgOrgContext ctx, String userId, String sessionId) {
        seedUser(
                ctx,
                userId,
                userId + "@corp.com",
                "Super " + userId,
                UserRole.SUPER_ADMIN,
                UserStatus.ACTIVE,
                AuthProvider.LOCAL,
                null,
                null,
                null);
        seedActiveSession(ctx, sessionId, userId);
        Instant now = ctx.clock().instant();
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@corp.com",
                        "Super " + userId,
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                sessionId);
    }

    public static void seedUser(
            PgOrgContext ctx,
            String id,
            String email,
            String displayName,
            UserRole role,
            UserStatus status,
            AuthProvider provider,
            String employeeNo,
            String externalUnionId,
            String externalOpenId) {
        Timestamp ts = Timestamp.from(ctx.clock().instant());
        ctx.jdbc()
                .update(
                        "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                                + " auth_provider, employee_no, external_union_id,"
                                + " external_open_id, created_at, updated_at)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        id,
                        email,
                        "argon2id_test_placeholder",
                        displayName,
                        status.value(),
                        role.value(),
                        provider.value(),
                        employeeNo,
                        externalUnionId,
                        externalOpenId,
                        ts,
                        ts);
    }

    public static void seedActiveSession(PgOrgContext ctx, String sessionId, String userId) {
        Instant now = ctx.clock().instant();
        ctx.jdbc()
                .update(
                        "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at,"
                                + " created_at) VALUES (?, ?, ?, ?, ?)",
                        sessionId,
                        userId,
                        "sha256_" + sessionId,
                        Timestamp.from(now.plusSeconds(3600)),
                        Timestamp.from(now));
    }

    public static void seedDepartment(
            PgOrgContext ctx,
            String id,
            String externalId,
            String parentId,
            String name,
            String path,
            Integer sortOrder,
            DepartmentStatus status) {
        Timestamp ts = Timestamp.from(ctx.clock().instant());
        ctx.jdbc()
                .update(
                        "INSERT INTO departments (id, external_id, parent_id, name, path,"
                                + " sort_order, status, last_synced_at, created_at, updated_at)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        id,
                        externalId,
                        parentId,
                        name,
                        path,
                        sortOrder != null ? sortOrder : 0,
                        status.value(),
                        ts,
                        ts,
                        ts);
    }

    public static void seedUserDepartment(
            PgOrgContext ctx, String userId, String departmentId, boolean primary) {
        ctx.jdbc()
                .update(
                        "INSERT INTO user_departments (user_id, department_id,"
                                + " primary_department) VALUES (?, ?, ?)",
                        userId,
                        departmentId,
                        primary);
    }

    public static void seedDeptAdminScope(
            PgOrgContext ctx, String userId, String departmentId, boolean includeSub) {
        ctx.jdbc()
                .update(
                        "INSERT INTO dept_admin_scopes (user_id, department_id,"
                                + " include_subdepartments, created_at) VALUES (?, ?, ?, ?)",
                        userId,
                        departmentId,
                        includeSub,
                        Timestamp.from(ctx.clock().instant()));
    }

    public static void expectFeishuTenantToken(MockRestServiceServer server) {
        server.expect(
                        requestTo(
                                FEISHU_TEST_BASE_URL
                                        + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(
                        withSuccess(
                                "{\"code\":0,\"tenant_access_token\":\"t_test\",\"expire\":7200}",
                                MediaType.APPLICATION_JSON));
    }

    public static void expectFeishuDepartments(MockRestServiceServer server, String itemsJson) {
        server.expect(
                        requestTo(
                                FEISHU_TEST_BASE_URL
                                        + "/open-apis/contact/v3/departments/0/children"
                                        + "?department_id_type=open_department_id"
                                        + "&fetch_child=true&page_size=50"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(
                        withSuccess(
                                "{\"code\":0,\"data\":{\"has_more\":false,\"items\":"
                                        + itemsJson
                                        + "}}",
                                MediaType.APPLICATION_JSON));
    }

    public static void expectFeishuDepartmentUsers(
            MockRestServiceServer server, String departmentExternalId, String itemsJson) {
        server.expect(
                        requestTo(
                                FEISHU_TEST_BASE_URL
                                        + "/open-apis/contact/v3/users/find_by_department"
                                        + "?department_id="
                                        + departmentExternalId
                                        + "&department_id_type=open_department_id"
                                        + "&user_id_type=open_id&page_size=50"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(
                        withSuccess(
                                "{\"code\":0,\"data\":{\"has_more\":false,\"items\":"
                                        + itemsJson
                                        + "}}",
                                MediaType.APPLICATION_JSON));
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

    @Intercepts({
            @Signature(
                    type = Executor.class,
                    method = "query",
                    args = {
                        MappedStatement.class,
                        Object.class,
                        RowBounds.class,
                        ResultHandler.class
                    }),
            @Signature(
                    type = Executor.class,
                    method = "update",
                    args = {MappedStatement.class, Object.class})
    })
    public static final class StatementCounter implements Interceptor {

        private final AtomicLong count = new AtomicLong();
        private final Map<String, AtomicLong> byStatement = new ConcurrentHashMap<>();

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            Object[] args = invocation.getArgs();
            if (args.length > 0 && args[0] instanceof MappedStatement statement) {
                count.incrementAndGet();
                byStatement
                        .computeIfAbsent(statement.getId(), ignored -> new AtomicLong())
                        .incrementAndGet();
            }
            return invocation.proceed();
        }

        @Override
        public Object plugin(Object target) {
            return Plugin.wrap(target, this);
        }

        @Override
        public void setProperties(Properties properties) {
        }

        public void reset() {
            count.set(0L);
            byStatement.clear();
        }

        public long count() {
            return count.get();
        }

        public long count(String statementId) {
            AtomicLong statements = byStatement.get(statementId);
            return statements != null ? statements.get() : 0L;
        }
    }
}
