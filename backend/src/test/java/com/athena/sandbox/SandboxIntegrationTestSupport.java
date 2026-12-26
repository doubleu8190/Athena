package com.athena.sandbox;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.TestProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.service.SessionFileService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sandbox 模块真实 PostgreSQL + 真实 MinIO + 可选本地 JDK HttpServer 远程沙盒网关集成测试支撑类。
 */
public final class SandboxIntegrationTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-06T11:00:00Z");

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";

    private SandboxIntegrationTestSupport() {}

    public record PgMinioSandboxContext(
            JdbcTemplate jdbc,
            Clock clock,
            SandboxProperties sandboxProperties,
            ObjectStorageService objectStorageService,
            SessionFileMapper sessionFileMapper,
            SessionFileService sessionFileService,
            SandboxToolExecutor sandboxToolExecutor) {}

    @FunctionalInterface
    public interface PgMinioAction {
        void run(PgMinioSandboxContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface GatewayResponder {
        void handle(HttpExchange exchange, String requestBody) throws IOException;
    }

    public record SandboxGatewayStub(
            HttpServer server,
            String baseUrl,
            AtomicReference<String> lastRequestBody,
            AtomicReference<GatewayResponder> responder)
            implements AutoCloseable {

        public void respondJson(int status, String json) {
            responder.set(
                    (exchange, body) -> {
                        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(status, bytes.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(bytes);
                        }
                    });
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    @FunctionalInterface
    public interface PgMinioGatewayAction {
        void run(
                PgMinioSandboxContext ctx,
                SandboxGatewayStub gateway,
                SandboxToolExecutor executor)
                throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class SandboxTestSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
            return new TransactionTemplate(txManager);
        }

        @Bean
        SessionFileService sessionFileService(
                SessionFileMapper sessionFileMapper,
                SessionMapper sessionMapper,
                ObjectStorageService objectStorageService,
                TransactionTemplate transactionTemplate,
                Clock clock) {
            return new SessionFileService(
                    sessionFileMapper,
                    new com.athena.session.service.SessionAccessService(sessionMapper),
                    objectStorageService,
                    transactionTemplate,
                    new com.athena.file.service.SessionFileTextReader(objectStorageService),
                    clock);
        }

        @Bean
        SandboxToolExecutor sandboxToolExecutor(
                SandboxProperties sandboxProperties,
                SessionFileMapper sessionFileMapper,
                SessionFileService sessionFileService,
                ObjectStorageService objectStorageService) {
            return new SandboxToolExecutor(
                    sandboxProperties,
                    new LocalProcessSandboxClient(sandboxProperties, com.athena.config.properties.SkillProperties.defaults()),
                    new com.athena.file.service.DefaultSandboxFilePort(sessionFileMapper, sessionFileService),
                    objectStorageService);
        }
    }

    public static void withIsolatedPgAndMinio(
            String prefix,
            Consumer<TestProperties.SandboxBuilder> sandboxCustomizer,
            PgMinioAction action)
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
        StorageProperties storageProps = probeMinioOrSkip();
        if (storageProps == null) {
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
            configuration.addMapper(SessionMapper.class);
            configuration.addMapper(SessionFileMapper.class);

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

            TestProperties.SandboxBuilder sandboxBuilder = TestProperties.sandbox();
            if (sandboxCustomizer != null) {
                sandboxCustomizer.accept(sandboxBuilder);
            }
            SandboxProperties sandboxProps = sandboxBuilder.build();
            ObjectStorageService objectStorageService = new ObjectStorageService(storageProps);
            Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(SandboxProperties.class, () -> sandboxProps);
                appCtx.registerBean(ObjectStorageService.class, () -> objectStorageService);
                appCtx.registerBean(
                        SessionMapper.class, () -> sqlSession.getMapper(SessionMapper.class));
                appCtx.registerBean(
                        SessionFileMapper.class,
                        () -> sqlSession.getMapper(SessionFileMapper.class));
                appCtx.register(SandboxTestSpringConfig.class);
                appCtx.refresh();

                PgMinioSandboxContext ctx =
                        new PgMinioSandboxContext(
                                jdbc,
                                clock,
                                sandboxProps,
                                objectStorageService,
                                appCtx.getBean(SessionFileMapper.class),
                                appCtx.getBean(SessionFileService.class),
                                appCtx.getBean(SandboxToolExecutor.class));
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static void withIsolatedPgMinioAndGateway(
            String prefix,
            Consumer<TestProperties.SandboxBuilder> sandboxCustomizer,
            PgMinioGatewayAction action)
            throws Exception {
        withIsolatedPgAndMinio(
                prefix,
                sandboxCustomizer,
                ctx -> {
                    try (SandboxGatewayStub gateway = startGatewayStub()) {
                        SandboxProperties remoteProps =
                                TestProperties.sandbox(ctx.sandboxProperties())
                                        .endpoint(gateway.baseUrl())
                                        .authToken("test-sandbox-token")
                                        .build();
                        PgMinioSandboxContext updatedCtx =
                                new PgMinioSandboxContext(
                                        ctx.jdbc(),
                                        ctx.clock(),
                                        remoteProps,
                                        ctx.objectStorageService(),
                                        ctx.sessionFileMapper(),
                                        ctx.sessionFileService(),
                                        ctx.sandboxToolExecutor());
                        RemoteHttpSandboxClient client =
                                new RemoteHttpSandboxClient(remoteProps, new OkHttpClient());
                        SandboxToolExecutor executor =
                                new SandboxToolExecutor(
                                        remoteProps,
                                        client,
                                        new com.athena.file.service.DefaultSandboxFilePort(
                                                ctx.sessionFileMapper(), ctx.sessionFileService()),
                                        updatedCtx.objectStorageService());
                        action.run(updatedCtx, gateway, executor);
                    }
                });
    }

    public static SandboxGatewayStub startGatewayStub() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        AtomicReference<String> lastReq = new AtomicReference<>();
        AtomicReference<GatewayResponder> responder =
                new AtomicReference<>(
                        (exchange, body) -> {
                            byte[] bytes =
                                    "{\"exit_code\":0,\"timed_out\":false,\"output\":\"ok\"}"
                                            .getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().add("Content-Type", "application/json");
                            exchange.sendResponseHeaders(200, bytes.length);
                            try (OutputStream out = exchange.getResponseBody()) {
                                out.write(bytes);
                            }
                        });
        server.createContext(
                "/v1/execute",
                exchange -> {
                    String body =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    lastReq.set(body);
                    responder.get().handle(exchange, body);
                });
        server.start();
        String baseUrl = "http://localhost:" + server.getAddress().getPort();
        return new SandboxGatewayStub(server, baseUrl, lastReq, responder);
    }

    public static void seedUserAndSession(
            JdbcTemplate jdbc, String userId, String sessionId, Instant now) {
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId,
                userId + "@example.com",
                "argon2id_test_placeholder",
                userId,
                UserStatus.ACTIVE.value(),
                UserRole.MEMBER.value(),
                AuthProvider.LOCAL.value(),
                Timestamp.from(now),
                Timestamp.from(now));
        jdbc.update(
                "INSERT INTO sessions (id, owner_id, title, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                sessionId,
                userId,
                "Sandbox Test Session",
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedRunAndToolCall(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            String runId,
            String toolCallId,
            Instant now) {
        Timestamp ts = Timestamp.from(now);
        String modelProfileId = "mp_sbx_test";
        String triggerMsgId = "cmsg_" + toolCallId;
        String callMsgId = "emsg_" + toolCallId;
        TransactionTemplate tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(jdbc.getDataSource())));
        tx.executeWithoutResult(
                status -> {
                    jdbc.update(
                            "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                    + " api_key_ciphertext, api_key_nonce, api_key_encryption_key_version,"
                                    + " enabled, created_at, updated_at)"
                                    + " VALUES ('llmprov_' || ?, 'Sandbox Test Provider', 'standard_openai',"
                                    + " 'http://localhost', ?::bytea, ?::bytea, 1, true, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            modelProfileId,
                            new byte[] {1},
                            new byte[] {2},
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol,"
                                    + " base_url, model, context_window_tokens,"
                                    + " tokenizer_encoding, max_output_tokens,"
                                    + " request_timeout_seconds, execution_timeout_seconds,"
                                    + " max_concurrency, created_at, updated_at)"
                                    + " VALUES (?, 'llmprov_' || ?, 'Sandbox Test Model', 'chat_completions',"
                                    + " 'http://localhost', 'test-model',"
                                    + " 8192, 'cl100k_base', 2048, 30, 60, 4, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            modelProfileId,
                            modelProfileId,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO conversation_messages (id, session_id, role, status,"
                                    + " sequence, parts, run_id, context_turn_id, created_at,"
                                    + " metadata)"
                                    + " VALUES (?, ?, 'user', 'completed', 1, '[]'::jsonb, ?,"
                                    + " 'turn_1', ?, '{}'::jsonb)",
                            triggerMsgId,
                            sessionId,
                            runId,
                            ts);
                    jdbc.update(
                            "INSERT INTO runs (id, session_id, owner_id, status,"
                                    + " trigger_message_id, context_cutoff_sequence,"
                                    + " model_profile_id, main_prompt_version_id,"
                                    + " queued_at, created_at,"
                                    + " updated_at)"
                                    + " VALUES (?, ?, ?, 'running', ?, 1, ?,"
                                    + " 'sysprompt_main_initial', ?, ?, ?)",
                            runId,
                            sessionId,
                            userId,
                            triggerMsgId,
                            modelProfileId,
                            ts,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO execution_messages (id, session_id, run_id, thread_id,"
                                    + " sequence, role, parts, created_at, metadata)"
                                    + " VALUES (?, ?, ?, ?, 1, 'assistant', '[]'::jsonb, ?,"
                                    + " '{}'::jsonb)",
                            callMsgId,
                            sessionId,
                            runId,
                            runId,
                            ts);
                    jdbc.update(
                            "INSERT INTO run_tool_calls (id, run_id, session_id,"
                                    + " protocol_tool_call_id, ordinal, tool_id, tool_kind,"
                                    + " function_name, execution_epoch, status, call_message_id)"
                                    + " VALUES (?, ?, ?, ?, 1, 'sandbox_execute', 'builtin',"
                                    + " 'sandbox_execute', 1, 'executing', ?)",
                            toolCallId,
                            runId,
                            sessionId,
                            "proto_" + toolCallId,
                            callMsgId);
                });
    }

    public static void seedSessionFileRow(
            JdbcTemplate jdbc,
            String fileId,
            String sessionId,
            String ownerId,
            String filename,
            String mimeType,
            long sizeBytes,
            String sha256,
            String objectKey,
            Instant now) {
        jdbc.update(
                "INSERT INTO session_files (id, session_id, owner_id, source, filename, mime_type,"
                        + " size_bytes, content_sha256, object_key, idempotency_key,"
                        + " request_fingerprint, extraction_status, created_at)"
                        + " VALUES (?, ?, ?, 'upload', ?, ?, ?, ?, ?, ?, ?, 'none', ?)",
                fileId,
                sessionId,
                ownerId,
                filename,
                mimeType,
                sizeBytes,
                sha256,
                objectKey,
                "idem_" + fileId,
                sha256,
                Timestamp.from(now));
    }

    public static void deleteQuietly(ObjectStorageService storage, String key) {
        try {
            storage.delete(key);
        } catch (Exception ignored) {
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

    private static StorageProperties probeMinioOrSkip() throws IOException {
        StorageProperties storageProps = loadStorageProperties();
        String endpoint = storageProps.endpoint().trim();
        String fullEndpoint =
                endpoint.startsWith("http://") || endpoint.startsWith("https://")
                        ? endpoint
                        : (storageProps.secure() ? "https://" : "http://") + endpoint;

        OkHttpClient probeHttp =
                new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(Duration.ofSeconds(5))
                        .writeTimeout(Duration.ofSeconds(5))
                        .build();
        try {
            MinioClient adminClient =
                    MinioClient.builder()
                            .endpoint(fullEndpoint)
                            .credentials(storageProps.accessKey(), storageProps.secretKey())
                            .httpClient(probeHttp)
                            .build();
            try {
                boolean exists =
                        adminClient.bucketExists(
                                BucketExistsArgs.builder().bucket(storageProps.bucket()).build());
                if (!exists) {
                    adminClient.makeBucket(
                            MakeBucketArgs.builder().bucket(storageProps.bucket()).build());
                }
                return storageProps;
            } catch (Exception e) {
                if (isMinioRequired()) {
                    fail(
                            "MinIO is required for integration tests ("
                                    + fullEndpoint
                                    + "): "
                                    + e.getMessage(),
                            e);
                }
                Assumptions.assumeTrue(false, "MinIO unavailable: " + e.getMessage());
                return null;
            }
        } finally {
            probeHttp.dispatcher().executorService().shutdown();
            probeHttp.connectionPool().evictAll();
        }
    }

    private static StorageProperties loadStorageProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind("athena.storage", StorageProperties.class).get();
    }

    private static boolean isPostgresRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static boolean isMinioRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_MINIO_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_MINIO_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
