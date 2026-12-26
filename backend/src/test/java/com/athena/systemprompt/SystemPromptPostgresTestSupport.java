package com.athena.systemprompt;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.systemprompt.service.SystemPromptService;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

public final class SystemPromptPostgresTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private SystemPromptPostgresTestSupport() {
    }

    public static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        public MutableClock(Instant initial) {
            this.current = new AtomicReference<>(Objects.requireNonNull(initial));
        }

        public void setInstant(Instant instant) {
            current.set(Objects.requireNonNull(instant));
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
            return current.get();
        }
    }

    public record PgContext(
            JdbcTemplate jdbc,
            SystemPromptService service,
            MutableClock clock) {
    }

    @FunctionalInterface
    public interface PgTestAction {
        void run(PgContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class SystemPromptTxConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        SystemPromptService systemPromptService(
                SystemPromptVersionMapper versionMapper,
                SystemPromptSettingMapper settingMapper,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                Clock clock) {
            return new SystemPromptService(
                    versionMapper,
                    settingMapper,
                    new SuperAdminSessionVerifier(authSessionMapper, new com.athena.org.service.UserLookupService(userMapper), clock),
                    clock);
        }
    }

    public static void withIsolatedSchema(String prefix, Instant initialClock, PgTestAction action)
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
            configuration.addMapper(SystemPromptVersionMapper.class);
            configuration.addMapper(SystemPromptSettingMapper.class);
            configuration.addMapper(AuthSessionMapper.class);
            configuration.addMapper(UserMapper.class);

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
            MutableClock clock = new MutableClock(initialClock);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(
                        SystemPromptVersionMapper.class,
                        () -> sqlSession.getMapper(SystemPromptVersionMapper.class));
                appCtx.registerBean(
                        SystemPromptSettingMapper.class,
                        () -> sqlSession.getMapper(SystemPromptSettingMapper.class));
                appCtx.registerBean(
                        AuthSessionMapper.class,
                        () -> sqlSession.getMapper(AuthSessionMapper.class));
                appCtx.registerBean(
                        UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.register(SystemPromptTxConfig.class);
                appCtx.refresh();

                SystemPromptService service = appCtx.getBean(SystemPromptService.class);
                action.run(new PgContext(jdbc, service, clock));
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static AuthContext seedSuperAdmin(
            PgContext ctx, String userId, String sessionId, Instant now) {
        String email = userId.toLowerCase() + "@corp.com";
        ctx.jdbc().update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'active', 'super_admin', 'local', ?, ?)",
                userId,
                email,
                "bcrypt_hash_placeholder",
                "SuperAdmin",
                Timestamp.from(now),
                Timestamp.from(now));
        ctx.jdbc().update(
                "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                sessionId,
                userId,
                "tok_" + sessionId,
                Timestamp.from(now.plus(Duration.ofHours(2))),
                Timestamp.from(now));
        return new AuthContext(
                new AuthUser(
                        userId,
                        email,
                        "SuperAdmin",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                sessionId);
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
