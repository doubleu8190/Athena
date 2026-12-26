package com.athena.session;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.service.SessionService;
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
import org.springframework.transaction.support.TransactionTemplate;

public final class SessionPostgresTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private SessionPostgresTestSupport() {
    }

    public record PgContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            TransactionTemplate transactionTemplate,
            SessionMapper sessionMapper,
            SessionService sessionService) {
    }

    @FunctionalInterface
    public interface PgTestAction {
        void run(PgContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class SessionTxConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        SessionService sessionService(SessionMapper sessionMapper, Clock clock) {
            return new SessionService(sessionMapper, null, clock);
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
            configuration.addMapper(SessionMapper.class);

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
            SessionMapper sessionMapper = sqlSession.getMapper(SessionMapper.class);
            Clock clock = Clock.fixed(clockInstant, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(SessionMapper.class, () -> sessionMapper);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.register(SessionTxConfig.class);
                appCtx.refresh();

                PlatformTransactionManager txManager =
                        appCtx.getBean(PlatformTransactionManager.class);
                SessionService sessionService = appCtx.getBean(SessionService.class);
                PgContext ctx = new PgContext(
                        ds,
                        jdbc,
                        new TransactionTemplate(txManager),
                        sessionMapper,
                        sessionService);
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

    public static void seedProject(
            PgContext ctx, String projectId, String ownerId, String name, Instant now) {
        ctx.jdbc().update(
                "INSERT INTO projects (id, owner_id, name, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                projectId,
                ownerId,
                name,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedActiveRun(
            PgContext ctx, String runId, String sessionId, String ownerId, Instant now) {
        String threadId = "thr_" + runId;
        String branchId = "br_" + runId;
        Timestamp ts = Timestamp.from(now);
        ctx.transactionTemplate()
                .executeWithoutResult(
                        status -> {
                            ctx.jdbc().update(
                                    "INSERT INTO threads (id, session_id, owner_id,"
                                            + " default_graph_version_id, created_at, updated_at)"
                                            + " VALUES (?, ?, ?, 'gv_athena_conversation_v1', ?, ?)",
                                    threadId,
                                    sessionId,
                                    ownerId,
                                    ts,
                                    ts);
                            ctx.jdbc().update(
                                    "INSERT INTO thread_branches (id, thread_id, name, status,"
                                            + " created_at, updated_at)"
                                            + " VALUES (?, ?, 'main', 'ACTIVE', ?, ?)",
                                    branchId,
                                    threadId,
                                    ts,
                                    ts);
                            ctx.jdbc().update(
                                    "UPDATE threads SET active_branch_id = ? WHERE id = ?",
                                    branchId,
                                    threadId);
                            ctx.jdbc().update(
                                    "INSERT INTO graph_runs (id, thread_id, branch_id,"
                                            + " graph_version_id, session_id, owner_id, origin,"
                                            + " trigger_type, trigger_payload, status,"
                                            + " execution_epoch, max_attempts, usage,"
                                            + " queued_at, created_at, updated_at)"
                                            + " VALUES (?, ?, ?, 'gv_athena_conversation_v1', ?, ?,"
                                            + " 'user', 'USER_MESSAGE', '{}'::jsonb, 'RUNNING', 1, 3,"
                                            + " '{}'::jsonb, ?, ?, ?)",
                                    runId,
                                    threadId,
                                    branchId,
                                    sessionId,
                                    ownerId,
                                    ts,
                                    ts,
                                    ts);
                        });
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
