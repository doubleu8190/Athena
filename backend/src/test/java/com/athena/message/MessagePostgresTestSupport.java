package com.athena.message;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.MyBatisPlusConfig;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.service.MessageService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

public final class MessagePostgresTestSupport {

        private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
        private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

        private MessagePostgresTestSupport() {
        }

        public record PgContext(
                        DataSource dataSource,
                        JdbcTemplate jdbc,
                        TransactionTemplate transactionTemplate,
                        ConversationMessageMapper conversationMessageMapper,
                        SessionMapper sessionMapper) {

                public MessageService createMessageService() {
                        return new MessageService(conversationMessageMapper, sessionMapper);
                }
        }

        @FunctionalInterface
        public interface PgTestAction {
                void run(PgContext ctx) throws Exception;
        }

        public static void withIsolatedSchema(String prefix, PgTestAction action) throws Exception {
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
                        new MyBatisPlusConfig()
                                        .mybatisConfigurationCustomizer()
                                        .customize(configuration);
                        configuration.addMapper(ConversationMessageMapper.class);
                        configuration.addMapper(SessionMapper.class);

                        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
                        factoryBean.setDataSource(ds);
                        factoryBean.setConfiguration(configuration);
                        GlobalConfig globalConfig = new GlobalConfig();
                        GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
                        dbConfig.setIdType(IdType.INPUT);
                        globalConfig.setDbConfig(dbConfig);
                        factoryBean.setGlobalConfig(globalConfig);

                        SqlSessionFactory factory = Objects.requireNonNull(factoryBean.getObject());
                        SqlSessionTemplate sqlSession = new SqlSessionTemplate(factory);
                        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));

                        PgContext ctx = new PgContext(
                                        ds,
                                        jdbc,
                                        tx,
                                        sqlSession.getMapper(ConversationMessageMapper.class),
                                        sqlSession.getMapper(SessionMapper.class));
                        action.run(ctx);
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

        public static void seedModelProfile(PgContext ctx, String profileId, Instant now) {
                ctx.jdbc().update(
                                "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                                + " api_key_ciphertext, api_key_nonce, api_key_encryption_key_version,"
                                                + " enabled, created_at, updated_at) "
                                                + "VALUES (?, 'Test Provider', 'standard_openai',"
                                                + " 'https://example.invalid', ?::bytea, ?::bytea, 1, true, ?, ?)"
                                                + " ON CONFLICT (id) DO NOTHING",
                                "llmprov_" + profileId,
                                new byte[] { 1 },
                                new byte[] { 2 },
                                Timestamp.from(now),
                                Timestamp.from(now));
                ctx.jdbc().update(
                                "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol, base_url, model,"
                                                + " context_window_tokens, tokenizer_encoding, max_output_tokens,"
                                                + " request_timeout_seconds, execution_timeout_seconds, max_concurrency,"
                                                + " created_at, updated_at) "
                                                + "VALUES (?, ?, 'Test Model', 'chat_completions', 'https://example.invalid',"
                                                + " 'gpt-test', 128000, 'o200k_base', 4096, 30, 120, 4, ?, ?)",
                                profileId,
                                "llmprov_" + profileId,
                                Timestamp.from(now),
                                Timestamp.from(now));
        }

        public static void seedSession(
                        PgContext ctx, String sessionId, String ownerId, Instant now, Instant deletedAt) {
                ctx.jdbc().update(
                                "INSERT INTO sessions (id, owner_id, title, last_message_sequence, origin,"
                                                + " created_at, updated_at, deleted_at) "
                                                + "VALUES (?, ?, 'Test Session', 0, 'user', ?, ?, ?)",
                                sessionId,
                                ownerId,
                                Timestamp.from(now),
                                Timestamp.from(now),
                                deletedAt != null ? Timestamp.from(deletedAt) : null);
        }

        public static void seedRun(
                        PgContext ctx,
                        String runId,
                        String sessionId,
                        String ownerId,
                        String modelProfileId,
                        String triggerMessageId,
                        String responseMessageId,
                        int depth,
                        String status,
                        Instant now) {
                ctx.jdbc().update(
                                "INSERT INTO runs (id, session_id, owner_id, status, trigger_message_id,"
                                                + " context_cutoff_sequence, model_profile_id, main_prompt_version_id,"
                                                + " queued_at, created_at, updated_at,"
                                                + " response_message_id, depth) "
                                                + "VALUES (?, ?, ?, ?, ?, 0, ?, 'sysprompt_main_initial',"
                                                + " ?, ?, ?, ?, ?)",
                                runId,
                                sessionId,
                                ownerId,
                                status,
                                triggerMessageId,
                                modelProfileId,
                                Timestamp.from(now),
                                Timestamp.from(now),
                                Timestamp.from(now),
                                responseMessageId,
                                depth);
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
