package com.athena.mcp;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.controller.McpController;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.service.McpService;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.security.crypto.SecretCipher;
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
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * mcp 模块真实 PostgreSQL 隔离 Schema + Spring 事务代理 + 真实 McpTransportClient 集成测试支撑类（零
 * Mock / 零 Proxy）。
 */
public final class McpPostgresTestSupport {

        public static final Instant DEFAULT_NOW = Instant.parse("2026-06-01T00:00:00Z");
        public static final byte[] TEST_SECRET_KEY = "0123456789abcdef0123456789abcdef"
                        .getBytes(StandardCharsets.UTF_8);

        private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
        private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

        private McpPostgresTestSupport() {
        }

        public record PgMcpContext(
                        DataSource dataSource,
                        JdbcTemplate jdbc,
                        Clock clock,
                        TransactionTemplate transactionTemplate,
                        McpServerMapper serverMapper,
                        McpToolMapper toolMapper,
                        AccessPolicyService accessPolicyService,
                        McpTransportClient transportClient,
                        SecretCipher secretCipher,
                        McpService mcpService) {
        }

        @FunctionalInterface
        public interface PgMcpAction {
                void run(PgMcpContext ctx) throws Exception;
        }

        @Configuration
        @EnableTransactionManagement(proxyTargetClass = true)
        static class McpTestSpringConfig {

                @Bean
                PlatformTransactionManager transactionManager(DataSource dataSource) {
                        return new DataSourceTransactionManager(dataSource);
                }

                @Bean
                TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
                        return new TransactionTemplate(txManager);
                }

                @Bean
                AccessPolicyService accessPolicyService(
                                UserMapper userMapper,
                                DepartmentMapper departmentMapper,
                                UserDepartmentMapper userDepartmentMapper,
                                DeptAdminScopeMapper deptAdminScopeMapper,
                                ResourceVisibilityGrantMapper grantMapper,
                                Clock clock) {
                        return new AccessPolicyService(
                                        new com.athena.org.service.UserLookupService(userMapper),
                                        departmentMapper,
                                        userDepartmentMapper,
                                        deptAdminScopeMapper,
                                        grantMapper,
                                        clock);
                }

                @Bean
                McpService mcpService(
                                McpServerMapper serverMapper,
                                McpToolMapper toolMapper,
                                AccessPolicyService accessPolicyService,
                                McpTransportClient transportClient,
                                AuthSessionMapper authSessionMapper,
                                UserMapper userMapper,
                                TransactionTemplate transactionTemplate,
                                McpProperties mcpProperties,
                                Clock clock) {
                        return new McpService(
                                        serverMapper,
                                        toolMapper,
                                        accessPolicyService,
                                        transportClient,
                                        new com.athena.mcp.service.McpToolDiscoveryService(toolMapper, transportClient),
                                        new SuperAdminSessionVerifier(authSessionMapper, new com.athena.org.service.UserLookupService(userMapper), clock),
                                        transactionTemplate,
                                        mcpProperties,
                                        clock);
                }
        }

        public static void withIsolatedSchema(String prefix, PgMcpAction action) throws Exception {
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
                OkHttpClient okHttpClient = new OkHttpClient();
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
                        configuration.addMapper(McpServerMapper.class);
                        configuration.addMapper(McpToolMapper.class);
                        configuration.addMapper(UserMapper.class);
                        configuration.addMapper(DepartmentMapper.class);
                        configuration.addMapper(UserDepartmentMapper.class);
                        configuration.addMapper(DeptAdminScopeMapper.class);
                        configuration.addMapper(ResourceVisibilityGrantMapper.class);
                        configuration.addMapper(AuthSessionMapper.class);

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
                        Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);

                        McpProperties mcpProperties =
                                TestProperties.mcp()
                                        .secretKey(Base64.getEncoder().encodeToString(TEST_SECRET_KEY))
                                        .secretKeyVersion(1)
                                        .stdioBaseEnvNames("PATH")
                                        .deadlineSeconds(10)
                                        .maxResponseBytes(2 * 1024 * 1024)
                                        .build();

                        McpTransportClient transportClient = new McpTransportClient(
                                        mcpProperties,
                                        okHttpClient,
                                        com.athena.mcp.client.McpSessionPoolProperties.defaults(),
                                        com.athena.config.properties.SecurityProperties.defaults());
                        SecretCipher secretCipher = new SecretCipher(TEST_SECRET_KEY, 1);

                        try (AnnotationConfigApplicationContext appCtx = new AnnotationConfigApplicationContext()) {
                                appCtx.registerBean(DataSource.class, () -> ds);
                                appCtx.registerBean(Clock.class, () -> clock);
                                appCtx.registerBean(McpProperties.class, () -> mcpProperties);
                                appCtx.registerBean(McpTransportClient.class, () -> transportClient);
                                appCtx.registerBean(
                                                McpServerMapper.class,
                                                () -> sqlSession.getMapper(McpServerMapper.class));
                                appCtx.registerBean(
                                                McpToolMapper.class,
                                                () -> sqlSession.getMapper(McpToolMapper.class));
                                appCtx.registerBean(UserMapper.class,
                                                () -> sqlSession.getMapper(UserMapper.class));
                                appCtx.registerBean(
                                                DepartmentMapper.class,
                                                () -> sqlSession.getMapper(DepartmentMapper.class));
                                appCtx.registerBean(
                                                UserDepartmentMapper.class,
                                                () -> sqlSession.getMapper(UserDepartmentMapper.class));
                                appCtx.registerBean(
                                                DeptAdminScopeMapper.class,
                                                () -> sqlSession.getMapper(DeptAdminScopeMapper.class));
                                appCtx.registerBean(
                                                ResourceVisibilityGrantMapper.class,
                                                () -> sqlSession.getMapper(
                                                                ResourceVisibilityGrantMapper.class));
                                appCtx.registerBean(
                                                AuthSessionMapper.class,
                                                () -> sqlSession.getMapper(AuthSessionMapper.class));
                                appCtx.register(McpTestSpringConfig.class);
                                appCtx.refresh();

                                PgMcpContext ctx = new PgMcpContext(
                                                ds,
                                                jdbc,
                                                clock,
                                                appCtx.getBean(TransactionTemplate.class),
                                                appCtx.getBean(McpServerMapper.class),
                                                appCtx.getBean(McpToolMapper.class),
                                                appCtx.getBean(AccessPolicyService.class),
                                                transportClient,
                                                secretCipher,
                                                appCtx.getBean(McpService.class));
                                action.run(ctx);
                        }
                } finally {
                        okHttpClient.dispatcher().executorService().shutdown();
                        okHttpClient.connectionPool().evictAll();
                        adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
        }

        public static MockMvc buildMockMvc(McpService mcpService) {
                ObjectMapper mapper = new ObjectMapper();
                mapper.findAndRegisterModules();
                mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                McpController controller = new McpController(mcpService);
                return MockMvcBuilders.standaloneSetup(controller)
                                .setControllerAdvice(new GlobalExceptionHandler())
                                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                                .build();
        }

        /**
         * 构造一个真实运行于 /bin/sh 的最小 JSON-RPC 2.0 Stdio MCP 辅助进程参数（支持动态工具列表 JSON）。
         */
        public static List<String> stdioMcpScriptArgs(String toolsJsonArray) {
                String script = "while IFS= read -r line; do "
                                + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                                + "case \"$line\" in "
                                + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                                + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"athena-it\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                                + "*\\\"tools/list\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":%s}}\\n' \"$id\" '"
                                + toolsJsonArray
                                + "' ;; "
                                + "esac; "
                                + "done";
                return List.of("-c", script);
        }

        /**
         * 构造一个从本地文件读取 tools JSON 数组的 Stdio MCP 辅助进程参数，便于验证 rediscover 增量工具对齐。
         */
        public static List<String> stdioMcpFileBackedScriptArgs(String toolsFilePath) {
                String script = "while IFS= read -r line; do "
                                + "id=$(printf '%s' \"$line\" | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                                + "case \"$line\" in "
                                + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                                + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"athena-it\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                                + "*\\\"tools/list\\\"*) tools=$(cat '"
                                + toolsFilePath
                                + "'); printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"tools\":%s}}\\n' \"$id\" \"$tools\" ;; "
                                + "esac; "
                                + "done";
                return List.of("-c", script);
        }

        public static AuthContext seedActiveSuperAdmin(
                        PgMcpContext ctx, String userId, String sessionId) {
                return seedUserWithSession(ctx, userId, sessionId, UserRole.SUPER_ADMIN);
        }

        public static AuthContext seedUserWithSession(
                        PgMcpContext ctx, String userId, String sessionId, UserRole role) {
                Instant now = ctx.clock().instant();
                Timestamp ts = Timestamp.from(now);
                ctx.jdbc()
                                .update(
                                                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                                                                + " auth_provider, created_at, updated_at)"
                                                                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                                userId,
                                                userId + "@corp.com",
                                                "argon2id_test_placeholder",
                                                "User " + userId,
                                                UserStatus.ACTIVE.value(),
                                                role.value(),
                                                AuthProvider.LOCAL.value(),
                                                ts,
                                                ts);
                ctx.jdbc()
                                .update(
                                                "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at,"
                                                                + " created_at) VALUES (?, ?, ?, ?, ?)",
                                                sessionId,
                                                userId,
                                                "sha256_" + sessionId,
                                                Timestamp.from(now.plusSeconds(3600)),
                                                ts);
                return new AuthContext(
                                new AuthUser(
                                                userId,
                                                userId + "@corp.com",
                                                "User " + userId,
                                                UserStatus.ACTIVE,
                                                role,
                                                AuthProvider.LOCAL,
                                                null,
                                                null,
                                                now,
                                                now),
                                sessionId);
        }

        public static void seedDepartment(PgMcpContext ctx, String id, String name) {
                Timestamp ts = Timestamp.from(ctx.clock().instant());
                ctx.jdbc()
                                .update(
                                                "INSERT INTO departments (id, external_id, parent_id, name, path,"
                                                                + " sort_order, status, created_at, updated_at)"
                                                                + " VALUES (?, ?, NULL, ?, ?, 0, ?, ?, ?)",
                                                id,
                                                "ext_" + id,
                                                name,
                                                "/" + id + "/",
                                                DepartmentStatus.ACTIVE.value(),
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
