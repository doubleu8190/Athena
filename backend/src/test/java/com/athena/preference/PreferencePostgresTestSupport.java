package com.athena.preference;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.service.PreferenceService;
import com.athena.project.mapper.ProjectMapper;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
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

public final class PreferencePostgresTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private PreferencePostgresTestSupport() {
    }

    public record PgContext(
            JdbcTemplate jdbc,
            DataSource dataSource,
            PreferenceService preferenceService,
            UserWorkProfileMapper profileMapper,
            UserMemoryMapper memoryMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper) {
    }

    @FunctionalInterface
    public interface PgTestAction {
        void run(PgContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class PreferenceTxConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        PreferenceService preferenceService(
                UserWorkProfileMapper profileMapper,
                UserMemoryMapper memoryMapper,
                UserMapper userMapper,
                Clock clock) {
            return new PreferenceService(profileMapper, new com.athena.org.service.UserLookupService(userMapper), clock);
        }
    }

    public static void withIsolatedSchema(String prefix, Instant clockInstant, PgTestAction action)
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
            configuration.addMapper(UserWorkProfileMapper.class);
            configuration.addMapper(UserMemoryMapper.class);
            configuration.addMapper(UserMapper.class);
            configuration.addMapper(ProjectMapper.class);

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
            UserWorkProfileMapper profileMapper = sqlSession.getMapper(UserWorkProfileMapper.class);
            UserMemoryMapper memoryMapper = sqlSession.getMapper(UserMemoryMapper.class);
            UserMapper userMapper = sqlSession.getMapper(UserMapper.class);
            ProjectMapper projectMapper = sqlSession.getMapper(ProjectMapper.class);
            Clock clock = Clock.fixed(clockInstant, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(UserWorkProfileMapper.class, () -> profileMapper);
                appCtx.registerBean(UserMemoryMapper.class, () -> memoryMapper);
                appCtx.registerBean(UserMapper.class, () -> userMapper);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.register(PreferenceTxConfig.class);
                appCtx.refresh();

                PreferenceService preferenceService = appCtx.getBean(PreferenceService.class);
                PgContext ctx = new PgContext(
                        jdbc,
                        ds,
                        preferenceService,
                        profileMapper,
                        memoryMapper,
                        userMapper,
                        projectMapper);
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static AuthContext seedMember(PgContext ctx, String userId, Instant now) {
        String email = userId.toLowerCase() + "@corp.com";
        ctx.jdbc().update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'active', 'member', 'local', ?, ?)",
                userId,
                email,
                "bcrypt_hash_placeholder",
                "Member",
                Timestamp.from(now),
                Timestamp.from(now));
        return new AuthContext(
                new AuthUser(
                        userId,
                        email,
                        "Member",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_" + userId);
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
