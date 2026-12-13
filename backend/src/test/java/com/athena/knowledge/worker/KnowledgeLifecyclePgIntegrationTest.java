package com.athena.knowledge.worker;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.access.service.AccessPolicyService;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import com.athena.knowledge.controller.KnowledgeController;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.service.KnowledgeDocumentService;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.knowledge.worker.KnowledgeWorkerScheduler;
import com.athena.llm.client.TokenCounter;
import com.athena.project.service.ProjectService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.storage.ObjectStorageService;
import com.athena.web.GlobalExceptionHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 真实 PostgreSQL + MyBatis-Plus + KnowledgeController API 集成测试：
 * 覆盖 P0 显式清空 pending_version_id / lease_until / error_code，以及 P1 租约超限收尾与清理重试互斥。
 */
class KnowledgeLifecyclePgIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    @Test
    void doubleReplaceAndManualRetryAfterFailure_doNotStickOn409() throws Exception {
        withIsolatedSchema((ds, jdbc, factory) -> {
            QdrantClient qdrant = mock(QdrantClient.class);
            RemoteEmbeddingClient embedding = mock(RemoteEmbeddingClient.class);
            when(embedding.profileId()).thenReturn("prof_pg");
            when(embedding.isConfigured()).thenReturn(true);
            AtomicBoolean failEmbedding = new AtomicBoolean(false);
            when(embedding.embed(anyList())).thenAnswer(inv -> {
                if (failEmbedding.get()) {
                    throw new EmbeddingException("embedding_fatal", false);
                }
                List<String> texts = inv.getArgument(0);
                List<float[]> vectors = new ArrayList<>(texts.size());
                for (int i = 0; i < texts.size(); i++) {
                    vectors.add(new float[] {0.1f, 0.2f});
                }
                return vectors;
            });

            Env env = wireEnv(ds, factory, qdrant, embedding);
            env.worker().start();
            try {
                // 1. 创建文档 -> 入库完成，pending_version_id / lease_until / error_code 必须显式为 NULL
                String docId = createTextDoc(env.mvc(), "kb_1", "Doc1", "Initial text content", "k-create-1");
                awaitJobState(jdbc, "ingest", latestVersionId(jdbc, docId), "done");

                assertDocumentPointers(jdbc, docId, latestVersionId(jdbc, docId), null);
                assertJobFieldsCleared(jdbc, latestVersionId(jdbc, docId), "done", true);

                // 2. 连续替换两次，每次都不会被残留 pending_version_id 卡在 409
                String v2 = replaceTextDoc(env.mvc(), "kb_1", docId, "Second version content", "k-rep-1");
                awaitJobState(jdbc, "ingest", v2, "done");
                assertDocumentPointers(jdbc, docId, v2, null);

                String v3 = replaceTextDoc(env.mvc(), "kb_1", docId, "Third version content", "k-rep-2");
                awaitJobState(jdbc, "ingest", v3, "done");
                assertDocumentPointers(jdbc, docId, v3, null);

                // 3. 第三次替换故意触发非重试终态失败 -> pending_version_id 显式清空
                failEmbedding.set(true);
                String v4 = replaceTextDoc(env.mvc(), "kb_1", docId, "Fourth version fails", "k-rep-3");
                awaitJobState(jdbc, "ingest", v4, "failed");

                assertDocumentPointers(jdbc, docId, v3, null);
                Map<String, Object> v4Row = jdbc.queryForMap(
                        "SELECT status, error_code, completed_at FROM knowledge_document_versions WHERE id = ?", v4);
                assertThat(v4Row.get("status")).isEqualTo("failed");
                assertThat(v4Row.get("error_code")).isEqualTo("embedding_fatal");
                assertThat(v4Row.get("completed_at")).isNotNull();
                assertJobFieldsCleared(jdbc, v4, "failed", false);

                // 4. 手动重试失败版本 -> 202 Accepted（不被卡在 409），version 的 error_code / completed_at 被清空，最终发布成功
                failEmbedding.set(false);
                env.mvc().perform(post("/api/v1/knowledge-bases/kb_1/documents/" + docId + "/versions/" + v4 + "/retry")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberContext()))
                        .andExpect(status().isAccepted());

                awaitJobState(jdbc, "ingest", v4, "done");
                assertDocumentPointers(jdbc, docId, v4, null);
                Map<String, Object> v4Ready = jdbc.queryForMap(
                        "SELECT status, error_code, completed_at FROM knowledge_document_versions WHERE id = ?", v4);
                assertThat(v4Ready.get("status")).isEqualTo("ready");
                assertThat(v4Ready.get("error_code")).isNull();
                assertThat(v4Ready.get("completed_at")).isNotNull();

                // 5. v5 失败后发布 v6，不能再重试旧失败版本 v5（避免覆盖当前版本 v6）
                failEmbedding.set(true);
                String v5Fail = replaceTextDoc(env.mvc(), "kb_1", docId, "Fifth version fails", "k-rep-4");
                awaitJobState(jdbc, "ingest", v5Fail, "failed");

                failEmbedding.set(false);
                String v6Ok = replaceTextDoc(env.mvc(), "kb_1", docId, "Sixth version succeeds", "k-rep-5");
                awaitJobState(jdbc, "ingest", v6Ok, "done");
                assertDocumentPointers(jdbc, docId, v6Ok, null);

                env.mvc().perform(post("/api/v1/knowledge-bases/kb_1/documents/" + docId + "/versions/" + v5Fail + "/retry")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberContext()))
                        .andExpect(status().isUnprocessableEntity());
                assertDocumentPointers(jdbc, docId, v6Ok, null);
            } finally {
                env.worker().stop();
            }
        });
    }

    @Test
    void retryAfterStagedChunks_preservesChunkCountAndWarnings() throws Exception {
        withIsolatedSchema((ds, jdbc, factory) -> {
            QdrantClient qdrant = mock(QdrantClient.class);
            RemoteEmbeddingClient embedding = mock(RemoteEmbeddingClient.class);
            when(embedding.profileId()).thenReturn("prof_pg");
            when(embedding.isConfigured()).thenReturn(true);
            when(embedding.embed(anyList())).thenAnswer(inv -> {
                List<String> texts = inv.getArgument(0);
                List<float[]> vectors = new ArrayList<>(texts.size());
                for (int i = 0; i < texts.size(); i++) {
                    vectors.add(new float[] {0.5f, 0.6f});
                }
                return vectors;
            });

            AtomicBoolean failUpsert = new AtomicBoolean(true);
            doAnswer(inv -> {
                if (failUpsert.get()) {
                    throw new RuntimeException("simulated_qdrant_fatal");
                }
                return null;
            }).when(qdrant).upsert(anyList());

            Env env = wireEnv(ds, factory, qdrant, embedding);
            env.worker().start();
            try {
                String docId = createTextDoc(env.mvc(), "kb_1", "StagedDoc", "Chunk reuse content", "k-stage-1");
                String verId = latestVersionId(jdbc, docId);
                awaitJobState(jdbc, "ingest", verId, "failed");

                jdbc.update(
                        "UPDATE knowledge_document_versions SET warnings = '[\"ocr_low_confidence\"]'::jsonb WHERE id = ?",
                        verId);

                failUpsert.set(false);
                env.mvc().perform(post("/api/v1/knowledge-bases/kb_1/documents/" + docId + "/versions/" + verId + "/retry")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberContext()))
                        .andExpect(status().isAccepted());

                awaitJobState(jdbc, "ingest", verId, "done");
                awaitJobState(jdbc, "index_cleanup", "ver:" + verId, "done");

                Map<String, Object> readyVer = jdbc.queryForMap(
                        "SELECT status, chunk_count, warnings::text AS warnings FROM knowledge_document_versions WHERE id = ?",
                        verId);
                assertThat(readyVer.get("status")).isEqualTo("ready");
                assertThat(((Number) readyVer.get("chunk_count")).intValue()).isEqualTo(1);
                assertThat((String) readyVer.get("warnings")).contains("ocr_low_confidence");
            } finally {
                env.worker().stop();
            }
        });
    }

    @Test
    void expiredLeaseAtMaxAttempts_finalizesAndBlocksRetryUntilCleanupCompletes() throws Exception {
        withIsolatedSchema((ds, jdbc, factory) -> {
            QdrantClient qdrant = mock(QdrantClient.class);
            RemoteEmbeddingClient embedding = mock(RemoteEmbeddingClient.class);
            when(embedding.profileId()).thenReturn("prof_pg");
            when(embedding.isConfigured()).thenReturn(true);
            when(embedding.embed(anyList())).thenAnswer(inv -> {
                List<String> texts = inv.getArgument(0);
                List<float[]> vectors = new ArrayList<>(texts.size());
                for (int i = 0; i < texts.size(); i++) {
                    vectors.add(new float[] {0.3f, 0.4f});
                }
                return vectors;
            });

            List<String> qdrantEvents = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch cleanupEntered = new CountDownLatch(1);
            CountDownLatch allowCleanupFinish = new CountDownLatch(1);
            doAnswer(inv -> {
                qdrantEvents.add("delete");
                cleanupEntered.countDown();
                assertThat(allowCleanupFinish.await(10, TimeUnit.SECONDS)).isTrue();
                return null;
            }).when(qdrant).delete(eq("version_id"), org.mockito.ArgumentMatchers.anyString());
            doAnswer(inv -> {
                qdrantEvents.add("upsert");
                return null;
            }).when(qdrant).upsert(anyList());

            Env env = wireEnv(ds, factory, qdrant, embedding);

            // 1. 创建文档，但先不启动轮询调度器，手动模拟该版本在 attempt=3 时租约过期（如 OOM）
            String docId = createTextDoc(env.mvc(), "kb_1", "OomDoc", "OOM version content", "k-oom-1");
            String verId = latestVersionId(jdbc, docId);
            jdbc.update(
                    "UPDATE knowledge_jobs SET status='processing', attempt_count=3, execution_epoch=3, lease_expires_at=now() - interval '1 minute' WHERE target_id=?",
                    verId);

            // 2. 触发 claimNextJob：达到 MAX_ATTEMPTS 后不派发执行，而是直接终态失败 + 清空 pending_version_id + 登记 index_cleanup
            assertThat(env.worker().claimNextJob()).isNull();

            assertDocumentPointers(jdbc, docId, null, null);
            Map<String, Object> jobRow = jdbc.queryForMap(
                    "SELECT status, error_code, lease_expires_at FROM knowledge_jobs WHERE kind='ingest' AND target_id=?", verId);
            assertThat(jobRow.get("status")).isEqualTo("failed");
            assertThat(jobRow.get("error_code")).isEqualTo("knowledge_lease_exhausted");
            assertThat(jobRow.get("lease_expires_at")).isNull();

            Map<String, Object> verRow = jdbc.queryForMap(
                    "SELECT status, error_code FROM knowledge_document_versions WHERE id=?", verId);
            assertThat(verRow.get("status")).isEqualTo("failed");
            assertThat(verRow.get("error_code")).isEqualTo("knowledge_lease_exhausted");

            Integer cleanupCount = jdbc.queryForObject(
                    "SELECT count(*) FROM knowledge_jobs WHERE kind='index_cleanup' AND target_id=? AND status='queued'",
                    Integer.class,
                    "ver:" + verId);
            assertThat(cleanupCount).isEqualTo(1);

            // 3. 在后台执行 index_cleanup 并卡在 qdrant.delete 上，同时发起手动重试
            env.worker().start();
            assertThat(cleanupEntered.await(10, TimeUnit.SECONDS)).isTrue();

            env.mvc().perform(post("/api/v1/knowledge-bases/kb_1/documents/" + docId + "/versions/" + verId + "/retry")
                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberContext()))
                    .andExpect(status().isAccepted());

            // 4. 清理尚未完成期间，重试的 ingest 任务必须处于等待状态，不能被抢占或写入 Qdrant
            Thread.sleep(1200);
            String retryIngestState = jdbc.queryForObject(
                    "SELECT status FROM knowledge_jobs WHERE kind='ingest' AND target_id=? ORDER BY created_at DESC LIMIT 1",
                    String.class,
                    verId);
            assertThat(retryIngestState).isEqualTo("queued");
            assertThat(qdrantEvents).containsExactly("delete");

            // 5. 放行清理任务后，先完成 delete，再执行重试写入 upsert，最终版本发布成功
            allowCleanupFinish.countDown();
            awaitJobState(jdbc, "index_cleanup", "ver:" + verId, "done");
            awaitJobState(jdbc, "ingest", verId, "done");

            assertDocumentPointers(jdbc, docId, verId, null);
            assertThat(qdrantEvents).containsExactly("delete", "upsert");
            env.worker().stop();
        });
    }

    private record Env(MockMvc mvc, KnowledgeWorkerScheduler worker) {}

    private static Env wireEnv(
            DriverManagerDataSource ds,
            SqlSessionFactory factory,
            QdrantClient qdrant,
            RemoteEmbeddingClient embedding) {
        SqlSessionTemplate session = new SqlSessionTemplate(factory);
        KnowledgeBaseMapper baseMapper = session.getMapper(KnowledgeBaseMapper.class);
        KnowledgeDocumentMapper docMapper = session.getMapper(KnowledgeDocumentMapper.class);
        KnowledgeDocumentVersionMapper verMapper = session.getMapper(KnowledgeDocumentVersionMapper.class);
        KnowledgeJobMapper jobMapper = session.getMapper(KnowledgeJobMapper.class);
        KnowledgeSourceMapper sourceMapper = session.getMapper(KnowledgeSourceMapper.class);
        KnowledgeChunkMapper chunkMapper = session.getMapper(KnowledgeChunkMapper.class);
        KnowledgeIndexStageMapper stageMapper = session.getMapper(KnowledgeIndexStageMapper.class);
        KnowledgeRequestMapper requestMapper = session.getMapper(KnowledgeRequestMapper.class);
        ProjectKnowledgeBaseMapper projectKbMapper = session.getMapper(ProjectKnowledgeBaseMapper.class);

        AccessPolicyService accessPolicyService = mock(AccessPolicyService.class);
        ProjectService projectService = mock(ProjectService.class);
        Clock clock = Clock.systemUTC();

        KnowledgeService knowledgeService = new KnowledgeService(
                baseMapper, jobMapper, projectKbMapper, accessPolicyService, projectService, clock);
        ObjectStorageService storage = mock(ObjectStorageService.class);
        DocumentParserService parser = mock(DocumentParserService.class);
        KnowledgeDocumentService documentService = new KnowledgeDocumentService(
                knowledgeService,
                sourceMapper,
                docMapper,
                verMapper,
                jobMapper,
                requestMapper,
                storage,
                parser,
                embedding,
                clock);
        KnowledgeSearchService searchService = mock(KnowledgeSearchService.class);

        ObjectMapper webMapper = new ObjectMapper();
        webMapper.findAndRegisterModules();
        webMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        webMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new KnowledgeController(knowledgeService, documentService, searchService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(webMapper))
                .build();

        ChineseTokenizer tokenizer = new ChineseTokenizer();
        KnowledgeIndexService indexService =
                new KnowledgeIndexService(chunkMapper, stageMapper, qdrant, embedding, tokenizer);
        TextChunker chunker = new TextChunker(new TokenCounter());
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        AthenaProperties props = new AthenaProperties();
        props.getWorkers().getKnowledge().setWorkerConcurrency(2);
        props.getWorkers().getKnowledge().setOwnerConcurrency(2);

        KnowledgeWorkerScheduler worker = new KnowledgeWorkerScheduler(
                jobMapper,
                baseMapper,
                docMapper,
                verMapper,
                sourceMapper,
                chunkMapper,
                storage,
                parser,
                chunker,
                embedding,
                tx,
                props,
                qdrant,
                stageMapper,
                indexService,
                knowledgeService);
        return new Env(mvc, worker);
    }

    private static String createTextDoc(
            MockMvc mvc, String baseId, String title, String text, String idempotencyKey) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/knowledge-bases/" + baseId + "/documents/text")
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("title", title, "text", text)))
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberContext()))
                .andExpect(status().isAccepted())
                .andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        return body.path("document_id").asText();
    }

    private static String replaceTextDoc(
            MockMvc mvc, String baseId, String docId, String text, String idempotencyKey) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/knowledge-bases/" + baseId + "/documents/" + docId + "/versions/text")
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("title", "Doc1", "text", text)))
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberContext()))
                .andExpect(status().isAccepted())
                .andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        return body.path("version_id").asText();
    }

    private static String latestVersionId(JdbcTemplate jdbc, String docId) {
        return jdbc.queryForObject(
                "SELECT id FROM knowledge_document_versions WHERE document_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class,
                docId);
    }

    private static void assertDocumentPointers(
            JdbcTemplate jdbc, String docId, String expectedActive, String expectedPending) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT active_version_id, pending_version_id FROM knowledge_documents WHERE id = ?", docId);
        assertThat(row.get("active_version_id")).isEqualTo(expectedActive);
        assertThat(row.get("pending_version_id")).isEqualTo(expectedPending);
    }

    private static void assertJobFieldsCleared(
            JdbcTemplate jdbc, String targetId, String expectedState, boolean expectErrorNull) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, lease_expires_at, error_code FROM knowledge_jobs WHERE kind='ingest' AND target_id=? ORDER BY created_at DESC LIMIT 1",
                targetId);
        assertThat(row.get("status")).isEqualTo(expectedState);
        assertThat(row.get("lease_expires_at")).isNull();
        if (expectErrorNull) {
            assertThat(row.get("error_code")).isNull();
        }
    }

    private static void awaitJobState(JdbcTemplate jdbc, String kind, String targetId, String expectedState)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        AtomicReference<String> last = new AtomicReference<>();
        while (System.nanoTime() < deadline) {
            List<String> states = jdbc.queryForList(
                    "SELECT status FROM knowledge_jobs WHERE kind=? AND target_id=? ORDER BY created_at DESC LIMIT 1",
                    String.class,
                    kind,
                    targetId);
            if (!states.isEmpty()) {
                last.set(states.get(0));
                if (expectedState.equals(states.get(0))) {
                    return;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for " + kind + " " + targetId + " -> " + expectedState + ", last=" + last.get());
    }

    private static AuthContext memberContext() {
        return new AuthContext(
                new AuthUser(
                        "u1",
                        "u1@corp.com",
                        "User1",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        Instant.now(),
                        Instant.now()),
                "ses_1");
    }

    @FunctionalInterface
    private interface PgRunner {
        void run(DriverManagerDataSource ds, JdbcTemplate jdbc, SqlSessionFactory factory) throws Exception;
    }

    private static void withIsolatedSchema(PgRunner runner) throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        DriverManagerDataSource adminDs = new DriverManagerDataSource(baseUrl, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = "knowledge_lifecycle_test_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public",
                    user,
                    pass);
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            jdbc.update("INSERT INTO users(id,status,auth_provider,created_at,updated_at) VALUES('u1','active','mock',now(),now())");
            jdbc.update("INSERT INTO knowledge_bases(id,owner_id,name,visibility_scope,created_at,updated_at) VALUES('kb_1','u1','TestKB','personal',now(),now())");

            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.addMapper(KnowledgeBaseMapper.class);
            configuration.addMapper(KnowledgeDocumentMapper.class);
            configuration.addMapper(KnowledgeDocumentVersionMapper.class);
            configuration.addMapper(KnowledgeJobMapper.class);
            configuration.addMapper(KnowledgeSourceMapper.class);
            configuration.addMapper(KnowledgeChunkMapper.class);
            configuration.addMapper(KnowledgeIndexStageMapper.class);
            configuration.addMapper(KnowledgeRequestMapper.class);
            configuration.addMapper(ProjectKnowledgeBaseMapper.class);

            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(ds);
            factory.setConfiguration(configuration);
            GlobalConfig globalConfig = new GlobalConfig();
            GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
            dbConfig.setIdType(IdType.INPUT);
            globalConfig.setDbConfig(dbConfig);
            factory.setGlobalConfig(globalConfig);

            runner.run(ds, jdbc, Objects.requireNonNull(factory.getObject()));
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
