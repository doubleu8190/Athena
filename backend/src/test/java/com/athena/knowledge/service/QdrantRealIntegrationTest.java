package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.OcrProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.TextChunker.ChunkPiece;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.worker.KnowledgeSearchHookImpl;
import com.athena.knowledge.worker.KnowledgeWorkerScheduler;
import com.athena.llm.client.TokenCounter;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.RetrievalOptions;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt-in real PostgreSQL + Qdrant + BGE-M3. Uses an isolated schema and collection. */
@EnabledIfEnvironmentVariable(named = "QDRANT_TEST_URL", matches = ".+")
class QdrantRealIntegrationTest {

    @Test
    void migratesBackfillsComparesQualityAndChecksIsolation() throws Exception {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        var env = new StandardEnvironment();
        var ds =
                new DriverManagerDataSource(
                        env.resolvePlaceholders(defaults.getProperty("spring.datasource.url")),
                        env.resolvePlaceholders(defaults.getProperty("spring.datasource.username")),
                        env.resolvePlaceholders(defaults.getProperty("spring.datasource.password")));
        String schema = "qdrant_validation_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(ds).execute("CREATE SCHEMA " + schema);
        ds.setUrl(
                ds.getUrl()
                        + (ds.getUrl().contains("?") ? "&" : "?")
                        + "currentSchema="
                        + schema
                        + ",public");
        var jdbc = new JdbcTemplate(ds);
        Flyway.configure()
                .dataSource(ds)
                .schemas(schema)
                .defaultSchema(schema)
                .target("4")
                .load()
                .migrate();
        var props = new AthenaProperties();
        props.getEmbedding()
                .setBaseUrl(env.resolvePlaceholders(defaults.getProperty("athena.embedding.base-url")));
        props.getEmbedding()
                .setModel(env.resolvePlaceholders(defaults.getProperty("athena.embedding.model")));
        props.getEmbedding()
                .setApiKey(env.resolvePlaceholders(defaults.getProperty("athena.embedding.api-key")));
        props.getQdrant().setUrl(System.getenv("QDRANT_TEST_URL"));
        props.getQdrant().setCollection(schema);
        var http = new OkHttpClient();
        var qdrant = new QdrantClient(props, http);
        var embedding = new RemoteEmbeddingClient(props, http);
        var tokenizer = new ChineseTokenizer();
        var cases =
                JacksonConfig.sharedJsonMapper()
                        .readTree(
                                new ClassPathResource("knowledge/qdrant-quality-cases.json")
                                        .getInputStream());
        List<String> texts = new ArrayList<>();
        cases.forEach(c -> texts.add(c.path("text").asText()));
        List<float[]> vectors = embedding.embed(texts);
        jdbc.update(
                "INSERT INTO users(id,status,auth_provider,created_at,updated_at)"
                        + " VALUES('u1','active','mock',now(),now()),('u2','active','mock',now(),now())");
        jdbc.update(
                "INSERT INTO knowledge_bases(id,owner_id,name,created_at,updated_at)"
                        + " VALUES('kb','u1','Validation',now(),now())");
        for (int i = 0; i < cases.size(); i++) {
            String id = cases.get(i).path("id").asText();
            seed(jdbc, id, "u1", texts.get(i), embedding.profileId(), vectors.get(i));
        }
        var rebuild = new KnowledgeReindexService(jdbc, qdrant, embedding, tokenizer);
        rebuild.rebuild(null, 4, System.out);
        long count = qdrant.count();
        rebuild.rebuild(null, 4, System.out);
        assertThat(qdrant.count()).isEqualTo(count).isEqualTo(cases.size());

        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(KnowledgeChunkMapper.class);
        configuration.addMapper(KnowledgeIndexStageMapper.class);
        configuration.addMapper(KnowledgeBaseMapper.class);
        configuration.addMapper(KnowledgeDocumentMapper.class);
        configuration.addMapper(KnowledgeDocumentVersionMapper.class);
        configuration.addMapper(KnowledgeJobMapper.class);
        configuration.addMapper(KnowledgeSourceMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(configuration);
        try (var session = Objects.requireNonNull(factory.getObject()).openSession(true)) {
            var mapper = session.getMapper(KnowledgeChunkMapper.class);
            var stages = session.getMapper(KnowledgeIndexStageMapper.class);
            assertThat(mapper.visibleVersions("u1", List.of("kb"))).hasSize(cases.size());
            assertThat(mapper.visibleVersions("u2", List.of("kb"))).isEmpty();
            var versions =
                    mapper.visibleVersions("u1", List.of("kb")).stream()
                            .map(KnowledgeChunkMapper.VisibleVersion::versionId)
                            .toList();
            int oldHits = 0;
            int newHits = 0;
            int n = 0;
            long oldNanos = 0;
            long newNanos = 0;
            List<Map<String, Object>> report = new ArrayList<>();
            for (var c : cases) {
                for (var query : c.path("queries")) {
                    String text = query.asText();
                    var vec = embedding.embed(List.of(text)).get(0);
                    String keywords = tokenizer.buildQueryText(tokenizer.tokenize(text));
                    long start = System.nanoTime();
                    var baseline = legacy(jdbc, keywords, vec);
                    long oldTime = System.nanoTime() - start;
                    start = System.nanoTime();
                    var results =
                            qdrant.query(versions, keywords, vec, embedding.profileId(), .35, 40);
                    long newTime = System.nanoTime() - start;
                    String expected = c.path("id").asText();
                    boolean before = baseline.stream().limit(8).anyMatch(expected::equals);
                    boolean after =
                            results.stream().limit(8).anyMatch(p -> expected.equals(p.chunkId()));
                    if (before) {
                        oldHits++;
                    }
                    if (after) {
                        newHits++;
                    }
                    n++;
                    oldNanos += oldTime;
                    newNanos += newTime;
                    report.add(
                            Map.of(
                                    "query", text,
                                    "expected", expected,
                                    "old_hit_at_8", before,
                                    "new_hit_at_8", after,
                                    "old_ms", oldTime / 1e6,
                                    "new_ms", newTime / 1e6,
                                    "new_rank",
                                            java.util.stream.IntStream.range(0, results.size())
                                                    .filter(
                                                            i ->
                                                                    results.get(i)
                                                                            .chunkId()
                                                                            .equals(expected))
                                                    .map(i -> i + 1)
                                                    .findFirst()
                                                    .orElse(0)));
                    if (text.equals("HR-2026.01") || text.equals("ERR_BUILD_1042")) {
                        assertThat(results.get(0).chunkId()).isEqualTo(expected);
                    }
                }
            }
            Path reportPath = Path.of("target/qdrant-quality-report.json");
            Files.writeString(
                    reportPath,
                    JacksonConfig.sharedJsonMapper()
                            .writerWithDefaultPrettyPrinter()
                            .writeValueAsString(
                                    Map.of(
                                            "label_source",
                                            "agent-authored fixtures; pending human review",
                                            "queries", n,
                                            "old_recall_at_8", oldHits / (double) n,
                                            "new_recall_at_8", newHits / (double) n,
                                            "old_average_ms", oldNanos / 1e6 / n,
                                            "new_average_ms", newNanos / 1e6 / n,
                                            "cases", report)));
            assertThat(n).isGreaterThanOrEqualTo(30);
            assertThat(newHits).isGreaterThanOrEqualTo(oldHits);
            assertThat(
                            qdrant.query(
                                    versions,
                                    "不存在的编号xyz9912",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .isEmpty();

            seed(jdbc, "hidden", "u2", "HR-2026.01 私有内容", embedding.profileId(), vectors.get(0));
            seed(jdbc, "incompatible", "u1", "模型不兼容内容", "old_profile", null);
            rebuild.rebuild(null, 4, System.out);
            assertThat(mapper.visibleVersions("u1", List.of("kb")))
                    .noneMatch(v -> v.versionId().equals("v_hidden"));
            assertThat(
                            qdrant.query(
                                    List.of("v_incompatible"),
                                    "模型",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .hasSize(1);
            assertThat(
                            qdrant.query(
                                    List.of("v_incompatible"),
                                    "",
                                    vectors.get(0),
                                    embedding.profileId(),
                                    0,
                                    40))
                    .isEmpty();
            jdbc.update("UPDATE knowledge_documents SET active_version_id=NULL WHERE id='d_hidden'");
            assertThat(mapper.activeChunks("u1", List.of("kb"), List.of("hidden"))).isEmpty();
            jdbc.update("UPDATE knowledge_documents SET deleted_at=now() WHERE id='d_travel'");
            assertThat(mapper.activeChunks("u1", List.of("kb"), List.of("travel"))).isEmpty();
            assertThat(mapper.getVisibleChunk("u1", "kb", "travel")).isNull();
            jdbc.update("UPDATE knowledge_documents SET active_version_id=NULL WHERE id='d_leave'");
            assertThat(mapper.getVisibleChunk("u1", "kb", "leave")).isNotNull();
            assertThat(mapper.activeChunks("u1", List.of("kb"), List.of("leave"))).isEmpty();

            var access = new ToggleReadableKnowledgeService();
            RerankProperties disabledRerankProps = new RerankProperties();
            disabledRerankProps.setBaseUrl("");
            var rerankClient = new RemoteRerankClient(disabledRerankProps, http);
            var search =
                    new KnowledgeSearchService(
                            access,
                            null,
                            mapper,
                            tokenizer,
                            embedding,
                            new TokenCounter(),
                            props,
                            rerankClient,
                            qdrant);
            access.allowFirstThenEmpty();
            assertThat(search.search("u1", List.of("kb"), "VPN", 8, 2000, false).hits()).isEmpty();
            access.allowAlways();
            var hook = new KnowledgeSearchHookImpl(search);
            var context =
                    new BuiltinExecutionContext(
                            "u1", "session", null, List.of("kb"), null, RetrievalOptions.DEFAULT);
            var tool = hook.search(context, Map.of("query", "VPN", "limit", 8));
            assertThat(tool.success()).isTrue();
            @SuppressWarnings("unchecked")
            var okData = (Map<String, Object>) tool.outcome().get("data");
            assertThat((List<?>) okData.get("hits")).isNotEmpty();
            String embeddingUrl = props.getEmbedding().getBaseUrl();
            props.getEmbedding().setBaseUrl("");
            try {
                var lexical = hook.search(context, Map.of("query", "VPN", "limit", 8));
                assertThat(lexical.success()).isTrue();
                @SuppressWarnings("unchecked")
                var lexData = (Map<String, Object>) lexical.outcome().get("data");
                assertThat(lexData.get("channels")).isEqualTo(List.of("keyword"));
                assertThat(lexData.get("degraded_reasons").toString())
                        .contains("semantic_unavailable");
                assertThat((List<?>) lexData.get("hits")).isNotEmpty();
            } finally {
                props.getEmbedding().setBaseUrl(embeddingUrl);
            }
            qdrant.delete("version_id", "v_hidden");
            qdrant.delete("version_id", "v_hidden");

            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();
            stages.save("leave", KnowledgeIndexService.json(vectors.get(0)), "Validation");
            assertThat(KnowledgeIndexService.vector(stages.load("v_leave").get(0).vector()))
                    .hasSize(1024);
            stages.deleteVersion("v_leave");
            assertThat(stages.load("v_leave")).isEmpty();
            assertThat(mapper.versionChunks("v_leave")).hasSize(1);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM information_schema.columns WHERE"
                                            + " table_schema=? AND table_name='knowledge_chunks'"
                                            + " AND column_name IN"
                                            + " ('embedding','search_document')",
                                    Integer.class,
                                    schema))
                    .isZero();
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM information_schema.columns WHERE"
                                            + " table_schema=? AND"
                                            + " table_name='knowledge_index_staging' AND"
                                            + " column_name='index_text'",
                                    Integer.class,
                                    schema))
                    .isZero();
            rebuild.rebuild(null, 4, System.out);
            verifyRealPublication(
                    factory.getObject(), ds, jdbc, props, qdrant, embedding, tokenizer, http);
        }
        System.out.printf("qdrant_validation_schema=%s collection=%s%n", schema, schema);
    }

    private static void verifyRealPublication(
            SqlSessionFactory factory,
            DataSource ds,
            JdbcTemplate jdbc,
            AthenaProperties props,
            QdrantClient qdrant,
            RemoteEmbeddingClient embedding,
            ChineseTokenizer tokenizer,
            OkHttpClient http)
            throws Exception {
        var session = new SqlSessionTemplate(factory);
        var bases = session.getMapper(KnowledgeBaseMapper.class);
        var documents = session.getMapper(KnowledgeDocumentMapper.class);
        var versions = session.getMapper(KnowledgeDocumentVersionMapper.class);
        var jobs = session.getMapper(KnowledgeJobMapper.class);
        var sources = session.getMapper(KnowledgeSourceMapper.class);
        var chunks = session.getMapper(KnowledgeChunkMapper.class);
        var stages = session.getMapper(KnowledgeIndexStageMapper.class);
        var knowledge = new KnowledgeService(bases, jobs, null, null, null, Clock.systemUTC());
        var once = new AtomicBoolean();
        var index =
                new KnowledgeIndexService(chunks, stages, qdrant, embedding, tokenizer) {
                    @Override
                    public void indexVersion(
                            String versionId, String baseId, String title, String profileId) {
                        super.indexVersion(versionId, baseId, title, profileId);
                        if ("v_runtime".equals(versionId) && !once.getAndSet(true)) {
                            throw new TransientDataAccessResourceException(
                                    "simulated_after_remote_write");
                        }
                    }
                };
        jdbc.update(
                "INSERT INTO knowledge_documents(id,owner_id,knowledge_base_id,title,"
                        + "pending_version_id,created_at,updated_at)"
                        + " VALUES('d_runtime','u1','kb','Runtime title','v_runtime',now(),now())");
        jdbc.update(
                "INSERT INTO knowledge_document_versions(id,document_id,owner_id,source_text,"
                        + "content_sha256,embedding_profile_id,status,warnings,chunk_count,"
                        + "created_at)"
                        + " VALUES('v_runtime','d_runtime','u1','Runtime数据发布需要先确认向量索引写入成功。',"
                        + "'runtime',?,'queued','[]',0,now())",
                embedding.profileId());
        knowledge.enqueueIndexJob("u1", "ingest", "v_runtime", Instant.now());
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var chunkCalls = new AtomicInteger();
        var chunker =
                new TextChunker(new TokenCounter()) {
                    @Override
                    public List<ChunkPiece> chunk(List<TextBlock> blocks) {
                        chunkCalls.incrementAndGet();
                        return super.chunk(blocks);
                    }
                };
        var deleteFailedOnce = new AtomicBoolean();
        var cleanupClient =
                new QdrantClient(props, http) {
                    @Override
                    public void delete(String field, String value) {
                        if ("version_id".equals(field)
                                && "v_runtime".equals(value)
                                && !deleteFailedOnce.getAndSet(true)) {
                            throw new QdrantException("qdrant_http_503");
                        }
                        super.delete(field, value);
                    }
                };
        var storage = new ObjectStorageService(new StorageProperties());
        var parser =
                new DocumentParserService(
                        KnowledgeIntegrationTestSupport.DISABLED_OCR, new OcrProperties());
        var worker =
                new KnowledgeWorkerScheduler(
                        jobs,
                        bases,
                        documents,
                        versions,
                        sources,
                        chunks,
                        storage,
                        parser,
                        chunker,
                        embedding,
                        tx,
                        props,
                        cleanupClient,
                        stages,
                        index,
                        knowledge);
        try {
            worker.start();
            awaitState(jdbc, "retry");
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT active_version_id FROM knowledge_documents WHERE"
                                            + " id='d_runtime'",
                                    String.class))
                    .isNull();
            var before =
                    chunks.versionChunks("v_runtime").stream()
                            .map(KnowledgeChunkMapper.ChunkProjection::getId)
                            .toList();
            assertThat(before).hasSize(1);
            assertThat(stages.load("v_runtime")).hasSize(1);
            assertThat(chunks.visibleVersions("u1", List.of("kb")))
                    .noneMatch(v -> v.versionId().equals("v_runtime"));
            jdbc.update("UPDATE knowledge_jobs SET next_attempt_at=now() WHERE target_id='v_runtime'");
            awaitState(jdbc, "done");
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT active_version_id FROM knowledge_documents WHERE"
                                            + " id='d_runtime'",
                                    String.class))
                    .isEqualTo("v_runtime");
            assertThat(
                            chunks.versionChunks("v_runtime").stream()
                                    .map(KnowledgeChunkMapper.ChunkProjection::getId)
                                    .toList())
                    .isEqualTo(before);
            assertThat(stages.load("v_runtime")).isEmpty();
            assertThat(chunkCalls.get()).isEqualTo(1);
            assertThat(
                            qdrant.query(
                                    List.of("v_runtime"),
                                    "runtime",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .hasSize(1);
            jdbc.update("UPDATE knowledge_documents SET title='RenamedXYZ' WHERE id='d_runtime'");
            knowledge.enqueueIndexJob("u1", "reindex", "v_runtime", Instant.now());
            knowledge.enqueueIndexJob("u1", "reindex", "v_runtime", Instant.now());
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM knowledge_jobs WHERE kind='reindex' AND"
                                            + " target_id='v_runtime'",
                                    Integer.class))
                    .isEqualTo(1);
            awaitJob(jdbc, "reindex", "v_runtime", "done");
            assertThat(
                            qdrant.query(
                                    List.of("v_runtime"),
                                    "renamedxyz",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .hasSize(1);
            jdbc.update(
                    "INSERT INTO knowledge_document_versions(id,document_id,owner_id,source_text,"
                            + "content_sha256,embedding_profile_id,status,warnings,chunk_count,"
                            + "created_at)"
                            + " VALUES('v_runtime2','d_runtime','u1','Replacement新版本替换旧版本。',"
                            + "'runtime2',?,'queued','[]',0,now())",
                    embedding.profileId());
            jdbc.update(
                    "UPDATE knowledge_documents SET pending_version_id='v_runtime2' WHERE"
                            + " id='d_runtime'");
            knowledge.enqueueIndexJob("u1", "ingest", "v_runtime2", Instant.now());
            awaitJob(jdbc, "ingest", "v_runtime2", "done");
            awaitJob(jdbc, "index_cleanup", "ver:v_runtime", "retry");
            assertThat(
                            qdrant.query(
                                    List.of("v_runtime2"),
                                    "replacement",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .hasSize(1);
            jdbc.update(
                    "UPDATE knowledge_jobs SET next_attempt_at=now() WHERE kind='index_cleanup'"
                            + " AND target_id='ver:v_runtime'");
            awaitJob(jdbc, "index_cleanup", "ver:v_runtime", "done");
            assertThat(
                            qdrant.query(
                                    List.of("v_runtime"),
                                    "runtime",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .isEmpty();
            assertThat(chunks.getVisibleChunk("u1", "kb", before.get(0))).isNotNull();
            assertThat(chunks.activeChunks("u1", List.of("kb"), before)).isEmpty();
            jdbc.update("UPDATE knowledge_documents SET deleted_at=now() WHERE id='d_runtime'");
            knowledge.enqueueIndexJob("u1", "cleanup", "doc:d_runtime", Instant.now());
            awaitJob(jdbc, "cleanup", "doc:d_runtime", "done");
            assertThat(
                            qdrant.query(
                                    List.of("v_runtime2"),
                                    "replacement",
                                    null,
                                    embedding.profileId(),
                                    0,
                                    40))
                    .isEmpty();
        } finally {
            worker.stop();
        }
    }

    private static final class ToggleReadableKnowledgeService extends KnowledgeService {

        private final AtomicBoolean firstThenEmpty = new AtomicBoolean(false);
        private final AtomicInteger calls = new AtomicInteger(0);

        ToggleReadableKnowledgeService() {
            super(null, null, null, null, null, Clock.systemUTC());
        }

        void allowFirstThenEmpty() {
            calls.set(0);
            firstThenEmpty.set(true);
        }

        void allowAlways() {
            firstThenEmpty.set(false);
        }

        @Override
        Set<String> filterReadableBaseIds(String actorId, List<String> baseIds) {
            if (firstThenEmpty.get() && calls.incrementAndGet() > 1) {
                return Set.of();
            }
            return Set.copyOf(baseIds);
        }
    }

    private static void awaitState(JdbcTemplate jdbc, String expected) throws InterruptedException {
        awaitJob(jdbc, "ingest", "v_runtime", expected);
    }

    private static void awaitJob(JdbcTemplate jdbc, String kind, String target, String expected)
            throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < until) {
            var states =
                    jdbc.queryForList(
                            "SELECT status FROM knowledge_jobs WHERE target_id=? AND kind=?",
                            String.class,
                            target,
                            kind);
            if (states.size() == 1 && expected.equals(states.get(0))) {
                return;
            }
            if (states.contains("failed")) {
                throw new AssertionError("runtime job failed: " + kind);
            }
            Thread.sleep(50);
        }
        throw new AssertionError("timed out waiting for " + kind + ": " + expected);
    }

    private static void seed(
            JdbcTemplate jdbc, String id, String owner, String text, String profile, float[] vector) {
        jdbc.update(
                "INSERT INTO knowledge_documents(id,owner_id,knowledge_base_id,title,"
                        + "active_version_id,created_at,updated_at)"
                        + " VALUES(?,?,'kb','Validation',?,now(),now())",
                "d_" + id,
                owner,
                "v_" + id);
        jdbc.update(
                "INSERT INTO knowledge_document_versions(id,document_id,owner_id,source_text,"
                        + "content_sha256,embedding_profile_id,status,warnings,chunk_count,"
                        + "created_at)"
                        + " VALUES(?,?,?,?,?,?,'ready','[]',1,now())",
                "v_" + id,
                "d_" + id,
                owner,
                text,
                id,
                profile);
        String search = new ChineseTokenizer().buildSearchDocumentText(text);
        jdbc.update(
                "INSERT INTO knowledge_chunks(id,document_id,version_id,ordinal,content,locator,"
                        + "token_count,search_document,embedding)"
                        + " VALUES(?,?,?,0,?,'{\"kind\":\"text\"}',30,to_tsvector('simple',?),"
                        + "CAST(? AS vector))",
                id,
                "d_" + id,
                "v_" + id,
                text,
                search,
                vector == null ? null : KnowledgeIndexService.json(vector));
    }

    private static List<String> legacy(JdbcTemplate jdbc, String keywords, float[] vector) {
        Map<String, Double> scores = new LinkedHashMap<>();
        String tsquery =
                Arrays.stream(keywords.split("\\s+"))
                        .filter(s -> !s.isBlank())
                        .map(s -> "'" + s.replace("'", "''") + "'")
                        .reduce((a, b) -> a + " | " + b)
                        .orElse("");
        if (!tsquery.isBlank()) {
            add(
                    scores,
                    jdbc.queryForList(
                            "SELECT id FROM knowledge_chunks WHERE search_document @@"
                                    + " to_tsquery('simple',?) ORDER BY"
                                    + " ts_rank_cd(search_document,to_tsquery('simple',?)) DESC"
                                    + " LIMIT 40",
                            String.class,
                            tsquery,
                            tsquery));
        }
        String literal = KnowledgeIndexService.json(vector);
        add(
                scores,
                jdbc.queryForList(
                        "SELECT id FROM knowledge_chunks WHERE (embedding <=> CAST(? AS vector))"
                                + " <= .65 ORDER BY embedding <=> CAST(? AS vector) LIMIT 40",
                        String.class,
                        literal,
                        literal));
        return scores.entrySet().stream()
                .sorted(
                        Map.Entry.<String, Double>comparingByValue()
                                .reversed()
                                .thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey)
                .toList();
    }

    private static void add(Map<String, Double> scores, List<String> ids) {
        for (int i = 0; i < ids.size(); i++) {
            scores.merge(ids.get(i), 1.0 / (61 + i), Double::sum);
        }
    }
}
