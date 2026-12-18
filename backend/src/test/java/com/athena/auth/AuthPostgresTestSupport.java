package com.athena.auth;

import com.athena.config.properties.FeishuProperties;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.auth.controller.AuthController;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.AuthService;
import com.athena.auth.service.LoginRateLimiter;
import com.athena.auth.service.OAuthStateStore;
import com.athena.config.AthenaProperties;
import com.athena.org.client.FeishuClient;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthSessionPort;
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
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Auth 模块真实 PostgreSQL + Spring 事务代理 + 可选本地 Feishu JDK HttpServer 集成测试支撑类。
 */
public final class AuthPostgresTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-05T10:00:00Z");

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private AuthPostgresTestSupport() {}

    public static final class MutableClock extends Clock {
        private Instant current;

        public MutableClock(Instant initial) {
            this.current = initial;
        }

        public void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        public void setInstant(Instant instant) {
            this.current = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    public record PgAuthContext(
            JdbcTemplate jdbc,
            MutableClock clock,
            AthenaProperties properties,
            Argon2PasswordHasher passwordHasher,
            AuthSessionMapper authSessionMapper,
            AuthSessionPort authSessionPort,
            UserMapper userMapper,
            OrgService orgService,
            AuthService authService,
            AuthController authController,
            AuthPrecheckFilter authPrecheckFilter,
            OAuthStateStore oauthStateStore,
            LoginRateLimiter rateLimiter,
            StatementCounter statementCounter) {}

    @FunctionalInterface
    public interface PgAuthAction {
        void run(PgAuthContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface PgAuthFeishuAction {
        void run(PgAuthContext ctx, FeishuStubServer feishu) throws Exception;
    }

    public record FeishuStubServer(
            HttpServer server,
            String baseUrl,
            AtomicReference<String> userInfoJson)
            implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class AuthTestSpringConfig {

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

    public static void withIsolatedSchema(String prefix, PgAuthAction action) throws Exception {
        withIsolatedSchema(prefix, props -> {}, FeishuProperties.defaults(), null, action);
    }

    public static void withIsolatedSchema(
            String prefix,
            Consumer<AthenaProperties> propsCustomizer,
            String feishuBaseUrl,
            PgAuthAction action)
            throws Exception {
        withIsolatedSchema(prefix, propsCustomizer, FeishuProperties.defaults(), feishuBaseUrl, action);
    }

    public static void withIsolatedSchemaAndFeishu(
            String prefix,
            Consumer<AthenaProperties> propsCustomizer,
            FeishuProperties feishuProperties,
            String initialUserInfoJson,
            PgAuthFeishuAction action)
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
        try (FeishuStubServer feishu = startFeishuOAuthServer(initialUserInfoJson)) {
            withIsolatedSchema(
                    prefix,
                    propsCustomizer,
                    feishuProperties,
                    feishu.baseUrl(),
                    ctx -> action.run(ctx, feishu));
        }
    }

    public static void withIsolatedSchema(
            String prefix,
            Consumer<AthenaProperties> propsCustomizer,
            FeishuProperties feishuProperties,
            String feishuBaseUrl,
            PgAuthAction action)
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
            configuration.addMapper(AuthSessionMapper.class);
            configuration.addMapper(DepartmentMapper.class);
            configuration.addMapper(UserDepartmentMapper.class);
            configuration.addMapper(DeptAdminScopeMapper.class);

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

            AthenaProperties properties = new AthenaProperties();
            properties.setEnv("development");
            properties.setCookieSecure(false);
            if (propsCustomizer != null) {
                propsCustomizer.accept(properties);
            }
            MutableClock clock = new MutableClock(DEFAULT_NOW);
            FeishuProperties effectiveFeishu =
                    feishuProperties != null ? feishuProperties : FeishuProperties.defaults();
            FeishuClient feishuClient =
                    feishuBaseUrl != null
                            ? FeishuClient.forBaseUrl(effectiveFeishu, feishuBaseUrl, clock)
                            : new FeishuClient(effectiveFeishu, clock);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(AthenaProperties.class, () -> properties);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(FeishuClient.class, () -> feishuClient);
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
                appCtx.register(AuthTestSpringConfig.class);
                appCtx.refresh();

                PgAuthContext ctx =
                        new PgAuthContext(
                                jdbc,
                                clock,
                                properties,
                                appCtx.getBean(Argon2PasswordHasher.class),
                                appCtx.getBean(AuthSessionMapper.class),
                                appCtx.getBean(AuthSessionPort.class),
                                appCtx.getBean(UserMapper.class),
                                appCtx.getBean(OrgService.class),
                                appCtx.getBean(AuthService.class),
                                appCtx.getBean(AuthController.class),
                                appCtx.getBean(AuthPrecheckFilter.class),
                                appCtx.getBean(OAuthStateStore.class),
                                appCtx.getBean(LoginRateLimiter.class),
                                statementCounter);
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static FeishuStubServer startFeishuOAuthServer(String initialUserInfoJson)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        AtomicReference<String> userInfoRef = new AtomicReference<>(initialUserInfoJson);

        server.createContext(
                "/open-apis/auth/v3/tenant_access_token/internal",
                exchange -> {
                    byte[] body =
                            "{\"code\":0,\"tenant_access_token\":\"t_tok_123\",\"expire\":7200}"
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
        server.createContext(
                "/open-apis/authen/v1/oidc/access_token",
                exchange -> {
                    byte[] body =
                            "{\"code\":0,\"data\":{\"access_token\":\"u_tok_123\"}}"
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
        server.createContext(
                "/open-apis/authen/v1/user_info",
                exchange -> {
                    byte[] body = userInfoRef.get().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });

        server.start();
        String baseUrl = "http://localhost:" + server.getAddress().getPort();
        return new FeishuStubServer(server, baseUrl, userInfoRef);
    }

    public static MockMvc buildMvc(AuthController controller, AuthPrecheckFilter filter) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(filter)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    public static void seedUser(
            JdbcTemplate jdbc,
            String id,
            String email,
            String passwordHash,
            String displayName,
            UserRole role,
            UserStatus status,
            AuthProvider provider,
            Instant now) {
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id,
                email,
                passwordHash,
                displayName,
                status.value(),
                role.value(),
                provider.value(),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedDepartment(
            JdbcTemplate jdbc, String id, String externalId, String name, String path, Instant now) {
        jdbc.update(
                "INSERT INTO departments (id, external_id, name, path, sort_order, status,"
                        + " created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 0, 'active', ?, ?)",
                id,
                externalId,
                name,
                path,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedUserDepartment(
            JdbcTemplate jdbc, String userId, String departmentId, boolean primary) {
        jdbc.update(
                "INSERT INTO user_departments (user_id, department_id, primary_department)"
                        + " VALUES (?, ?, ?)",
                userId,
                departmentId,
                primary);
    }

    public static void seedDeptAdminScope(
            JdbcTemplate jdbc, String userId, String departmentId, String grantedBy, Instant now) {
        jdbc.update(
                "INSERT INTO dept_admin_scopes (user_id, department_id, include_subdepartments,"
                        + " granted_by, created_at) "
                        + "VALUES (?, ?, true, ?, ?)",
                userId,
                departmentId,
                grantedBy,
                Timestamp.from(now));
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
