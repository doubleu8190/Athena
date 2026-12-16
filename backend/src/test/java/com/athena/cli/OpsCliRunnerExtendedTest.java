package com.athena.cli;

import com.athena.config.properties.FeishuProperties;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.AuthService;
import com.athena.auth.service.AuthSessionPortAdapter;
import com.athena.config.AthenaProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.org.client.FeishuClient;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.storage.ObjectStorageService;
import com.athena.storage.ObjectStorageService.ObjectItem;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveBucketArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class OpsCliRunnerExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";

    private record PgCliContext(
            JdbcTemplate jdbc,
            AuthService authService,
            OrgService orgService,
            SessionFileMapper sessionFileMapper,
            Clock clock) {
    }

    @FunctionalInterface
    private interface PgCliAction {
        void run(PgCliContext ctx) throws Exception;
    }

    @FunctionalInterface
    private interface MinioCliAction {
        void run(ObjectStorageService storage) throws Exception;
    }

    @Test
    void bootstrapSuperAdminAndPromoteAdmin_persistInRealPostgres() throws Exception {
        withIsolatedSchema("cli_auth", ctx -> {
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

            OpsCliRunner runner = new OpsCliRunner(
                    ctx.authService(),
                    ctx.orgService(),
                    new ObjectStorageService(StorageProperties.defaults()),
                    ctx.sessionFileMapper(),
                    ctx.clock(),
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                    new ByteArrayInputStream("SecretPass1234!\n".getBytes(StandardCharsets.UTF_8)));

            int rcCreate = runner.execute(
                    new DefaultApplicationArguments(
                            "--athena.cli=bootstrap-super-admin",
                            "--email=admin@athena.local",
                            "--display-name=Ops Admin",
                            "--password-stdin"));
            assertThat(rcCreate).isZero();
            assertThat(outBuf.toString(StandardCharsets.UTF_8))
                    .contains("super_admin_created")
                    .contains("email=admin@athena.local");

            String adminId = ctx.jdbc()
                    .queryForObject(
                            "SELECT id FROM users WHERE email = 'admin@athena.local'",
                            String.class);
            assertThat(adminId).isNotBlank();

            Timestamp nowTs = Timestamp.from(NOW);
            Timestamp futureTs = Timestamp.from(NOW.plusSeconds(3600));
            ctx.jdbc()
                    .update(
                            "INSERT INTO auth_sessions(id, user_id, token_sha256, expires_at, revoked_at, created_at) "
                                    + "VALUES('ses_1', ?, ?, ?, NULL, ?)",
                            adminId,
                            "a".repeat(64),
                            futureTs,
                            nowTs);

            outBuf.reset();
            int rcReset = runner.execute(
                    new DefaultApplicationArguments(
                            "--athena.cli=bootstrap-super-admin",
                            "--email=admin@athena.local",
                            "--password=UpdatedPass5678!"));
            assertThat(rcReset).isZero();
            assertThat(outBuf.toString(StandardCharsets.UTF_8)).contains("super_admin_reset");
            Integer activeSessions = ctx.jdbc()
                    .queryForObject(
                            "SELECT count(*) FROM auth_sessions WHERE id = 'ses_1' AND revoked_at IS NULL",
                            Integer.class);
            assertThat(activeSessions).isZero();

            ctx.jdbc()
                    .update(
                            "INSERT INTO users(id, email, display_name, status, role, auth_provider, created_at, updated_at) "
                                    + "VALUES('u_alice', 'alice@athena.local', 'Alice', 'active', 'member', 'mock', ?, ?)",
                            nowTs,
                            nowTs);
            ctx.jdbc()
                    .update(
                            "INSERT INTO users(id, email, display_name, status, role, auth_provider, created_at, updated_at) "
                                    + "VALUES('u_bob', 'bob@athena.local', 'Bob', 'active', 'member', 'mock', ?, ?)",
                            nowTs,
                            nowTs);

            outBuf.reset();
            assertThat(
                            runner.execute(
                                    new DefaultApplicationArguments(
                                            "--athena.cli=promote-admin",
                                            "--email=alice@athena.local")))
                    .isZero();
            assertThat(outBuf.toString(StandardCharsets.UTF_8))
                    .contains("admin_promoted user_id=u_alice email=alice@athena.local");

            assertThat(
                            runner.execute(
                                    new DefaultApplicationArguments(
                                            "--athena.cli=promote-admin",
                                            "--user-id=u_bob")))
                    .isZero();

            assertThat(
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT role FROM users WHERE id = 'u_alice'",
                                            String.class))
                    .isEqualTo("super_admin");
            assertThat(
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT role FROM users WHERE id = 'u_bob'",
                                            String.class))
                    .isEqualTo("super_admin");

            errBuf.reset();
            assertThat(
                            runner.execute(
                                    new DefaultApplicationArguments(
                                            "--athena.cli=promote-admin",
                                            "--email=missing@athena.local")))
                    .isEqualTo(1);
            assertThat(errBuf.toString(StandardCharsets.UTF_8))
                    .contains("admin_promotion_unavailable");
        });
    }

    @Test
    void fileMaintenance_dryRunAndExecutePaginateRealMinioAndRespectPostgresReferences()
            throws Exception {
        withIsolatedSchema("cli_file_maint", ctx -> withIsolatedMinioBucket(storage -> {
            String referencedKey = "session-files/01-keep-referenced.txt";
            String orphanPage1Key = "session-files/02-orphan-page1.txt";
            String orphanPage2AKey = "session-files/03-orphan-page2a.txt";
            String orphanPage2BKey = "session-files/04-orphan-page2b.txt";
            String recentKey = "session-files/05-recent.txt";

            Timestamp nowTs = Timestamp.from(NOW);
            ctx.jdbc()
                    .update(
                            "INSERT INTO users(id, status, auth_provider, created_at, updated_at) "
                                    + "VALUES('u1', 'active', 'mock', ?, ?)",
                            nowTs,
                            nowTs);
            ctx.jdbc()
                    .update(
                            "INSERT INTO sessions(id, owner_id, title, origin, created_at, updated_at) "
                                    + "VALUES('sess_1', 'u1', 'S1', 'user', ?, ?)",
                            nowTs,
                            nowTs);
            ctx.jdbc()
                    .update(
                            "INSERT INTO session_files(id, session_id, owner_id, source, filename, "
                                    + "mime_type, size_bytes, content_sha256, object_key, "
                                    + "idempotency_key, request_fingerprint, extraction_status, created_at) "
                                    + "VALUES('sf_1', 'sess_1', 'u1', 'upload', 'keep.txt', "
                                    + "'text/plain', 4, ?, ?, 'ik_1', 'fp_1', 'none', ?)",
                            "0".repeat(64),
                            referencedKey,
                            nowTs);

            byte[] payload = "data".getBytes(StandardCharsets.UTF_8);
            storage.putBytes(referencedKey, payload, "text/plain");
            storage.putBytes(orphanPage1Key, payload, "text/plain");
            storage.putBytes(orphanPage2AKey, payload, "text/plain");
            storage.putBytes(orphanPage2BKey, payload, "text/plain");

            Instant oldMax = maxLastModified(storage, "session-files/");
            waitUntilNextSecond(oldMax);
            storage.putBytes(recentKey, payload, "text/plain");
            Instant recentModified = findLastModified(storage, "session-files/", recentKey);
            assertThat(recentModified).isAfter(oldMax);

            Clock maintenanceClock =
                    Clock.fixed(
                            oldMax.plusSeconds(OpsCliRunner.MIN_RETENTION_SECONDS),
                            ZoneOffset.UTC);

            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            OpsCliRunner runner = new OpsCliRunner(
                    ctx.authService(),
                    ctx.orgService(),
                    storage,
                    ctx.sessionFileMapper(),
                    maintenanceClock,
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                    new ByteArrayInputStream(new byte[0]));

            int dryRunCode = runner.execute(
                    new DefaultApplicationArguments(
                            "--athena.cli=file-maintenance",
                            "--page-size=2",
                            "--delete-batch-size=2"));
            assertThat(dryRunCode).isZero();
            assertThat(outBuf.toString(StandardCharsets.UTF_8))
                    .contains("\"mode\":\"dry-run\"")
                    .contains("\"examined_count\":5")
                    .contains("\"candidate_count\":4")
                    .contains("\"referenced_count\":1")
                    .contains("\"eligible_count\":3")
                    .contains("\"deleted_count\":0")
                    .contains("\"failed_count\":0");
            assertThat(storage.stat(referencedKey)).isNotNull();
            assertThat(storage.stat(orphanPage1Key)).isNotNull();
            assertThat(storage.stat(orphanPage2AKey)).isNotNull();
            assertThat(storage.stat(orphanPage2BKey)).isNotNull();
            assertThat(storage.stat(recentKey)).isNotNull();

            outBuf.reset();
            int execCode = runner.execute(
                    new DefaultApplicationArguments(
                            "--athena.cli=file-maintenance",
                            "--execute",
                            "--confirm-all-writers-stopped",
                            "--page-size=2",
                            "--delete-batch-size=2"));
            assertThat(execCode).isZero();
            assertThat(outBuf.toString(StandardCharsets.UTF_8))
                    .contains("\"mode\":\"execute\"")
                    .contains("\"examined_count\":5")
                    .contains("\"candidate_count\":4")
                    .contains("\"referenced_count\":1")
                    .contains("\"eligible_count\":3")
                    .contains("\"deleted_count\":3")
                    .contains("\"failed_count\":0");
            assertThat(storage.stat(referencedKey)).isNotNull();
            assertThat(storage.stat(recentKey)).isNotNull();
            assertThat(storage.stat(orphanPage1Key)).isNull();
            assertThat(storage.stat(orphanPage2AKey)).isNull();
            assertThat(storage.stat(orphanPage2BKey)).isNull();
        }));
    }

    @Test
    void fileMaintenance_referenceQueryFailurePreservesBatchAndReturnsExitCode1() throws Exception {
        withIsolatedSchema("cli_file_ref_err", ctx -> withIsolatedMinioBucket(storage -> {
            String orphanA = "session-files/01-orphan-keep-a.txt";
            String orphanB = "session-files/02-orphan-keep-b.txt";
            byte[] payload = "keep".getBytes(StandardCharsets.UTF_8);
            storage.putBytes(orphanA, payload, "text/plain");
            storage.putBytes(orphanB, payload, "text/plain");

            Instant oldMax = maxLastModified(storage, "session-files/");
            Clock maintenanceClock =
                    Clock.fixed(
                            oldMax.plusSeconds(OpsCliRunner.MIN_RETENTION_SECONDS),
                            ZoneOffset.UTC);

            ctx.jdbc().execute("ALTER TABLE session_files RENAME COLUMN object_key TO object_key_disabled");

            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            OpsCliRunner runner = new OpsCliRunner(
                    ctx.authService(),
                    ctx.orgService(),
                    storage,
                    ctx.sessionFileMapper(),
                    maintenanceClock,
                    new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                    new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                    new ByteArrayInputStream(new byte[0]));

            int execCode = runner.execute(
                    new DefaultApplicationArguments(
                            "--athena.cli=file-maintenance",
                            "--execute",
                            "--confirm-all-writers-stopped",
                            "--page-size=2",
                            "--delete-batch-size=2"));
            assertThat(execCode).isEqualTo(1);
            assertThat(outBuf.toString(StandardCharsets.UTF_8))
                    .contains("\"mode\":\"execute\"")
                    .contains("\"examined_count\":2")
                    .contains("\"candidate_count\":2")
                    .contains("\"referenced_count\":0")
                    .contains("\"eligible_count\":0")
                    .contains("\"deleted_count\":0")
                    .contains("\"failed_count\":2");
            assertThat(storage.stat(orphanA)).isNotNull();
            assertThat(storage.stat(orphanB)).isNotNull();
        }));
    }

    private static Instant maxLastModified(ObjectStorageService storage, String prefix) {
        return storage.list(prefix, null, 100).stream()
                .map(ObjectItem::lastModified)
                .filter(Objects::nonNull)
                .max(Comparator.naturalOrder())
                .orElseThrow(() -> new AssertionError("No objects found under prefix " + prefix));
    }

    private static Instant findLastModified(
            ObjectStorageService storage, String prefix, String objectKey) {
        return storage.list(prefix, null, 100).stream()
                .filter(item -> objectKey.equals(item.objectKey()))
                .map(ObjectItem::lastModified)
                .filter(Objects::nonNull)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Object not found: " + objectKey));
    }

    private static void waitUntilNextSecond(Instant reference) throws InterruptedException {
        long targetEpochSecond = reference.getEpochSecond() + 1;
        while (Instant.now().getEpochSecond() < targetEpochSecond) {
            Thread.sleep(50);
        }
    }

    private static void withIsolatedMinioBucket(MinioCliAction action) throws Exception {
        StorageProperties baseProps = loadStorageProperties();
        String endpoint = baseProps.endpoint().trim();
        String fullEndpoint =
                endpoint.startsWith("http://") || endpoint.startsWith("https://")
                        ? endpoint
                        : (baseProps.secure() ? "https://" : "http://") + endpoint;
        String bucket =
                "athena-cli-it-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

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
                            .credentials(baseProps.accessKey(), baseProps.secretKey())
                            .httpClient(probeHttp)
                            .build();
            try {
                adminClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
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
                return;
            }

            StorageProperties isolatedProps =
                    TestProperties.storage()
                            .endpoint(baseProps.endpoint())
                            .accessKey(baseProps.accessKey())
                            .secretKey(baseProps.secretKey())
                            .secure(baseProps.secure())
                            .bucket(bucket)
                            .build();
            try {
                action.run(new ObjectStorageService(isolatedProps));
            } finally {
                cleanupBucketQuietly(adminClient, bucket);
            }
        } finally {
            probeHttp.dispatcher().executorService().shutdown();
            probeHttp.connectionPool().evictAll();
        }
    }

    private static void cleanupBucketQuietly(MinioClient adminClient, String bucket) {
        try {
            Iterable<Result<Item>> objects =
                    adminClient.listObjects(
                            ListObjectsArgs.builder().bucket(bucket).recursive(true).build());
            for (Result<Item> result : objects) {
                Item item = result.get();
                adminClient.removeObject(
                        RemoveObjectArgs.builder()
                                .bucket(bucket)
                                .object(item.objectName())
                                .build());
            }
            adminClient.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
        } catch (Exception ignored) {
            // best-effort test bucket cleanup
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

    private static void withIsolatedSchema(String prefix, PgCliAction action) throws Exception {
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
            configuration.addMapper(UserMapper.class);
            configuration.addMapper(AuthSessionMapper.class);
            configuration.addMapper(DepartmentMapper.class);
            configuration.addMapper(UserDepartmentMapper.class);
            configuration.addMapper(DeptAdminScopeMapper.class);
            configuration.addMapper(SessionFileMapper.class);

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

            Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
            FeishuClient feishuClient = new FeishuClient(FeishuProperties.defaults(), clock);
            UserMapper userMapper = sqlSession.getMapper(UserMapper.class);
            AuthSessionMapper authSessionMapper = sqlSession.getMapper(AuthSessionMapper.class);
            OrgService orgService = new OrgService(
                    userMapper,
                    sqlSession.getMapper(DepartmentMapper.class),
                    sqlSession.getMapper(UserDepartmentMapper.class),
                    sqlSession.getMapper(DeptAdminScopeMapper.class),
                    new AuthSessionPortAdapter(authSessionMapper),
                    feishuClient,
                    tx,
                    clock);
            AuthService authService = new AuthService(
                    userMapper,
                    authSessionMapper,
                    orgService,
                    feishuClient,
                    null,
                    null,
                    new Argon2PasswordHasher(),
                    new AthenaProperties(),
                    tx,
                    clock);

            action.run(
                    new PgCliContext(
                            jdbc,
                            authService,
                            orgService,
                            sqlSession.getMapper(SessionFileMapper.class),
                            clock));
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
                fail("PostgreSQL is required for integration tests (" + url + "): " + e.getMessage(), e);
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

    private static boolean isMinioRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_MINIO_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_MINIO_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
