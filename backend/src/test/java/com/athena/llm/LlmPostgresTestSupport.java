package com.athena.llm;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.config.JacksonConfig;
import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.llm.controller.LlmController;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.model.LlmModels.LlmProviderCreateRequest;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.llm.service.LlmProviderService;
import com.athena.llm.service.ModelProfileService;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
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
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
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
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * LLM 模块真实 PostgreSQL 隔离 Schema 集成测试支撑类（0 Mock / 0 Proxy）。
 */
public final class LlmPostgresTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-06T10:00:00Z");
    public static final String TEST_SECRET_KEY_B64 =
            Base64.getEncoder()
                    .encodeToString(
                            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private LlmPostgresTestSupport() {}

    public record LlmTestContext(
            JdbcTemplate jdbc,
            Clock clock,
            McpProperties mcpProperties,
            LlmProperties llmProperties,
            LlmModelProfileVersionMapper profileMapper,
            LlmProviderMapper providerMapper,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            ModelProfileService modelProfileService,
            LlmProviderService providerService,
            MockMvc mockMvc) {}

    @FunctionalInterface
    public interface LlmContextAction {
        void run(LlmTestContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class LlmTestSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        LlmProviderDriverRegistry driverRegistry() {
            return LlmGatewayTestFactory.createDriverRegistry(
                    new OkHttpClient(), JacksonConfig.sharedJsonMapper());
        }

        @Bean
        LlmProviderService llmProviderService(
                LlmProviderMapper providerMapper,
                LlmModelProfileVersionMapper profileMapper,
                LlmProviderDriverRegistry driverRegistry,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                McpProperties mcpProperties,
                PlatformTransactionManager transactionManager,
                Clock clock) {
            return new LlmProviderService(
                    providerMapper,
                    profileMapper,
                    driverRegistry,
                    new SuperAdminSessionVerifier(authSessionMapper, new com.athena.org.service.UserLookupService(userMapper), clock),
                    mcpProperties,
                    transactionManager,
                    clock);
        }

        @Bean
        ModelProfileService modelProfileService(
                LlmModelProfileVersionMapper profileMapper,
                LlmProviderMapper providerMapper,
                LlmProviderDriverRegistry driverRegistry,
                LlmDefaultModelProfileMapper defaultMapper,
                LlmCompressionPolicyVersionMapper policyVersionMapper,
                LlmCurrentCompressionPolicyMapper currentPolicyMapper,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                McpProperties mcpProperties,
                LlmProperties llmProperties,
                Clock clock) {
            return new ModelProfileService(
                    profileMapper,
                    providerMapper,
                    driverRegistry,
                    defaultMapper,
                    policyVersionMapper,
                    currentPolicyMapper,
                    new SuperAdminSessionVerifier(authSessionMapper, new com.athena.org.service.UserLookupService(userMapper), clock),
                    mcpProperties,
                    llmProperties,
                    clock);
        }
    }

    public static void withIsolatedSchema(String prefix, LlmContextAction action) throws Exception {
        withIsolatedSchema(prefix, null, null, action);
    }

    public static void withIsolatedSchema(
            String prefix,
            Consumer<McpProperties> mcpCustomizer,
            Consumer<LlmProperties> llmCustomizer,
            LlmContextAction action)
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
            configuration.addMapper(LlmModelProfileVersionMapper.class);
            configuration.addMapper(LlmProviderMapper.class);
            configuration.addMapper(LlmDefaultModelProfileMapper.class);
            configuration.addMapper(LlmCompressionPolicyVersionMapper.class);
            configuration.addMapper(LlmCurrentCompressionPolicyMapper.class);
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

            McpProperties mcpProps =
                    TestProperties.mcp()
                            .secretKey(TEST_SECRET_KEY_B64)
                            .secretKeyVersion(1)
                            .build();
            if (mcpCustomizer != null) {
                mcpCustomizer.accept(mcpProps);
            }

            LlmProperties llmProps = LlmProperties.defaults();
            if (llmCustomizer != null) {
                llmCustomizer.accept(llmProps);
            }

            Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(McpProperties.class, () -> mcpProps);
                appCtx.registerBean(LlmProperties.class, () -> llmProps);
                appCtx.registerBean(
                        LlmModelProfileVersionMapper.class,
                        () -> sqlSession.getMapper(LlmModelProfileVersionMapper.class));
                appCtx.registerBean(
                        LlmProviderMapper.class,
                        () -> sqlSession.getMapper(LlmProviderMapper.class));
                appCtx.registerBean(
                        LlmDefaultModelProfileMapper.class,
                        () -> sqlSession.getMapper(LlmDefaultModelProfileMapper.class));
                appCtx.registerBean(
                        LlmCompressionPolicyVersionMapper.class,
                        () -> sqlSession.getMapper(LlmCompressionPolicyVersionMapper.class));
                appCtx.registerBean(
                        LlmCurrentCompressionPolicyMapper.class,
                        () -> sqlSession.getMapper(LlmCurrentCompressionPolicyMapper.class));
                appCtx.registerBean(
                        AuthSessionMapper.class,
                        () -> sqlSession.getMapper(AuthSessionMapper.class));
                appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
                appCtx.register(LlmTestSpringConfig.class);
                appCtx.refresh();

                ModelProfileService service = appCtx.getBean(ModelProfileService.class);
                LlmProviderService providerService = appCtx.getBean(LlmProviderService.class);
                MockMvc mockMvc = standaloneMockMvc(service, providerService);
                LlmTestContext ctx =
                        new LlmTestContext(
                                jdbc,
                                clock,
                                mcpProps,
                                llmProps,
                                appCtx.getBean(LlmModelProfileVersionMapper.class),
                                appCtx.getBean(LlmProviderMapper.class),
                                appCtx.getBean(LlmDefaultModelProfileMapper.class),
                                appCtx.getBean(LlmCompressionPolicyVersionMapper.class),
                                appCtx.getBean(LlmCurrentCompressionPolicyMapper.class),
                                appCtx.getBean(AuthSessionMapper.class),
                                appCtx.getBean(UserMapper.class),
                                service,
                                providerService,
                                mockMvc);
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static LlmProviderResponse createOpenAiProvider(
            LlmTestContext ctx, AuthContext admin, String name, String baseUrl, String apiKey) {
        return ctx.providerService()
                .createProvider(
                        admin,
                        new LlmProviderCreateRequest(
                                name,
                                StandardOpenAiDriver.DRIVER_KEY,
                                apiKey,
                                baseUrl,
                                null,
                                false))
                .provider();
    }

    public static MockMvc standaloneMockMvc(
            ModelProfileService service, LlmProviderService providerService) {
        ObjectMapper webMapper =
                JacksonConfig.sharedJsonMapper()
                        .copy()
                        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new LlmController(service, providerService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(webMapper))
                .build();
    }

    public static AuthContext seedUserWithActiveSession(
            JdbcTemplate jdbc, String userId, String sessionId, UserRole role, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId,
                userId + "@athena.local",
                "argon2id_test_placeholder",
                userId,
                UserStatus.ACTIVE.value(),
                role.value(),
                AuthProvider.LOCAL.value(),
                ts,
                ts);
        String tokenSha256 =
                String.format("%064x", Math.abs((userId + ":" + sessionId).hashCode()));
        jdbc.update(
                "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at, created_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                sessionId,
                userId,
                tokenSha256,
                Timestamp.from(now.plusSeconds(3600)),
                ts);
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@athena.local",
                        userId,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                sessionId);
    }

    public static void seedSubagentReferencingModel(
            JdbcTemplate jdbc, String subagentId, String modelProfileId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO subagents (id, slug, name, description, system_prompt,"
                        + " model_profile_id, allowed_tool_ids, enabled, visibility_scope,"
                        + " version, created_at, updated_at)"
                        + " VALUES (?, ?, ?, 'desc', 'prompt', ?, '[]'::jsonb, true,"
                        + " 'company', 1, ?, ?)",
                subagentId,
                "slug-" + subagentId,
                "Subagent " + subagentId,
                modelProfileId,
                ts,
                ts);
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
