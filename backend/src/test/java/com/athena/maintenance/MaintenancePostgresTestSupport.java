package com.athena.maintenance;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.service.MemoryIndexService;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.storage.ObjectStorageService;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

public final class MaintenancePostgresTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";
    private static final String REQUIRE_QDRANT_PROPERTY = "athena.it.require-qdrant";
    private static final String REQUIRE_QDRANT_ENV = "ATHENA_IT_REQUIRE_QDRANT";

    private MaintenancePostgresTestSupport() {
    }

    public record PgContext(
            JdbcTemplate jdbc,
            TransactionTemplate transactionTemplate,
            DatabaseMaintenanceMapper maintenanceMapper,
            UserMemoryMapper userMemoryMapper) {
    }

    public record QdrantContext(
            MemoryQdrantClient qdrantClient,
            MemoryIndexService memoryIndexService,
            String collectionName) {
    }

    @FunctionalInterface
    public interface PgTestAction {
        void run(PgContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface MinioTestAction {
        void run(ObjectStorageService storage) throws Exception;
    }

    @FunctionalInterface
    public interface QdrantTestAction {
        void run(QdrantContext qdrant) throws Exception;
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
            configuration.addMapper(DatabaseMaintenanceMapper.class);
            configuration.addMapper(UserMemoryMapper.class);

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
                    jdbc,
                    tx,
                    sqlSession.getMapper(DatabaseMaintenanceMapper.class),
                    sqlSession.getMapper(UserMemoryMapper.class));
            action.run(ctx);
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static void withRealMinio(MinioTestAction action) throws Exception {
        StorageProperties storageProps = loadYamlProperties("athena.storage", StorageProperties.class, StorageProperties.defaults());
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
            } catch (Exception e) {
                if (isRequired(REQUIRE_MINIO_PROPERTY, REQUIRE_MINIO_ENV)) {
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
            action.run(new ObjectStorageService(storageProps));
        } finally {
            probeHttp.dispatcher().executorService().shutdown();
            probeHttp.connectionPool().evictAll();
        }
    }

    public static void withIsolatedQdrantCollection(String prefix, QdrantTestAction action)
            throws Exception {
        QdrantProperties baseQdrant = loadYamlProperties("athena.qdrant", QdrantProperties.class, QdrantProperties.defaults());
        EmbeddingProperties embeddingProps = loadYamlProperties("athena.embedding", EmbeddingProperties.class, EmbeddingProperties.defaults());
        String baseUrl = baseQdrant.url().replaceAll("/+$", "");
        String collection =
                "athena_memories_" + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        QdrantProperties qdrantProps = TestProperties.qdrant(baseQdrant)
                .memoryCollection(collection)
                .timeoutSeconds(5)
                .build();

        OkHttpClient http =
                new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(Duration.ofSeconds(5))
                        .writeTimeout(Duration.ofSeconds(5))
                        .build();
        try {
            if (!isQdrantHealthy(http, baseUrl, qdrantProps.apiKey())) {
                return;
            }
            MemoryQdrantClient qdrantClient = new MemoryQdrantClient(qdrantProps, embeddingProps, http);
            qdrantClient.initialize();
            MemoryIndexService memoryIndexService =
                    new MemoryIndexService(
                            qdrantClient,
                            new RemoteEmbeddingClient(embeddingProps, http),
                            new ChineseTokenizer());
            try {
                action.run(new QdrantContext(qdrantClient, memoryIndexService, collection));
            } finally {
                memoryIndexService.shutdown();
                deleteQdrantCollectionQuietly(http, baseUrl, collection, qdrantProps.apiKey());
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    private static boolean isQdrantHealthy(OkHttpClient http, String baseUrl, String apiKey) {
        Request.Builder req = new Request.Builder().url(baseUrl + "/healthz").get();
        if (apiKey != null && !apiKey.isBlank()) {
            req.header("api-key", apiKey);
        }
        try (Response resp = http.newCall(req.build()).execute()) {
            if (resp.isSuccessful()) {
                return true;
            }
            String message = "Qdrant health check returned HTTP " + resp.code();
            if (isRequired(REQUIRE_QDRANT_PROPERTY, REQUIRE_QDRANT_ENV)) {
                fail("Qdrant is required for integration tests (" + baseUrl + "): " + message);
            }
            Assumptions.assumeTrue(false, message);
            return false;
        } catch (IOException e) {
            if (isRequired(REQUIRE_QDRANT_PROPERTY, REQUIRE_QDRANT_ENV)) {
                fail(
                        "Qdrant is required for integration tests ("
                                + baseUrl
                                + "): "
                                + e.getMessage(),
                        e);
            }
            Assumptions.assumeTrue(false, "Qdrant unavailable: " + e.getMessage());
            return false;
        }
    }

    private static void deleteQdrantCollectionQuietly(
            OkHttpClient http, String baseUrl, String collection, String apiKey) {
        Request.Builder req =
                new Request.Builder()
                        .url(baseUrl + "/collections/" + collection)
                        .delete();
        if (apiKey != null && !apiKey.isBlank()) {
            req.header("api-key", apiKey);
        }
        try (Response ignored = http.newCall(req.build()).execute()) {
            // best-effort test collection cleanup
        } catch (IOException ignored) {
            // best-effort test collection cleanup
        }
    }

    private static <T> T loadYamlProperties(String prefix, Class<T> type, T fallback) throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind(prefix, type).orElse(fallback);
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
        return isRequired(REQUIRE_POSTGRES_PROPERTY, REQUIRE_POSTGRES_ENV)
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static boolean isRequired(String sysProp, String envVar) {
        return Boolean.parseBoolean(System.getProperty(sysProp))
                || "true".equalsIgnoreCase(System.getenv(envVar));
    }
}
