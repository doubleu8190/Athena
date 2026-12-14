package com.athena.knowledge.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.KnowledgeIntegrationTestSupport.KnowledgeContext;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 真实 PostgreSQL + 真实 Qdrant + MyBatis-Plus + KnowledgeController API 集成测试：
 * 覆盖 P0 显式清空 pending_version_id / lease_until / error_code，以及 P1 租约超限收尾与清理重试互斥。
 */
class KnowledgeLifecyclePgIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    @Test
    void doubleReplaceAndManualRetryAfterFailure_doNotStickOn409() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_life_retry",
                false,
                null,
                ctx -> {
                    AuthContext auth =
                            KnowledgeIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "TestKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    ctx.workerScheduler().start();
                    // 1. 创建文档 -> 入库完成，pending_version_id / lease_until / error_code 必须显式为 NULL
                    String docId =
                            createTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    "Doc1",
                                    "Initial text content",
                                    "k-create-1");
                    String v1 = latestVersionId(ctx.jdbc(), docId);
                    KnowledgeIntegrationTestSupport.awaitJobState(ctx.jdbc(), "ingest", v1, "done");

                    assertDocumentPointers(ctx.jdbc(), docId, v1, null);
                    assertJobFieldsCleared(ctx.jdbc(), v1, "done", true);

                    // 2. 连续替换两次，每次都不会被残留 pending_version_id 卡在 409
                    String v2 =
                            replaceTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    docId,
                                    "Second version content",
                                    "k-rep-1");
                    KnowledgeIntegrationTestSupport.awaitJobState(ctx.jdbc(), "ingest", v2, "done");
                    assertDocumentPointers(ctx.jdbc(), docId, v2, null);

                    String v3 =
                            replaceTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    docId,
                                    "Third version content",
                                    "k-rep-2");
                    KnowledgeIntegrationTestSupport.awaitJobState(ctx.jdbc(), "ingest", v3, "done");
                    assertDocumentPointers(ctx.jdbc(), docId, v3, null);

                    // 3. 第三次替换故意触发非重试终态失败（HTTP 400）-> pending_version_id 显式清空
                    ctx.embeddingServer().setAlwaysFail(true, 400);
                    String v4 =
                            replaceTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    docId,
                                    "Fourth version fails",
                                    "k-rep-3");
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", v4, "failed");

                    assertDocumentPointers(ctx.jdbc(), docId, v3, null);
                    Map<String, Object> v4Row =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code, completed_at FROM"
                                                    + " knowledge_document_versions WHERE id = ?",
                                            v4);
                    assertThat(v4Row.get("status")).isEqualTo("failed");
                    assertThat((String) v4Row.get("error_code")).isNotBlank();
                    assertThat(v4Row.get("completed_at")).isNotNull();
                    assertJobFieldsCleared(ctx.jdbc(), v4, "failed", false);

                    // 4. 手动重试失败版本 -> 202 Accepted（不被卡在 409），version 的 error_code / completed_at 被清空，最终发布成功
                    ctx.embeddingServer().setAlwaysFail(false, 200);
                    ctx.mockMvc()
                            .perform(
                                    post(
                                                    "/api/v1/knowledge-bases/"
                                                            + kb.id()
                                                            + "/documents/"
                                                            + docId
                                                            + "/versions/"
                                                            + v4
                                                            + "/retry")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isAccepted());

                    KnowledgeIntegrationTestSupport.awaitJobState(ctx.jdbc(), "ingest", v4, "done");
                    assertDocumentPointers(ctx.jdbc(), docId, v4, null);
                    Map<String, Object> v4Ready =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code, completed_at FROM"
                                                    + " knowledge_document_versions WHERE id = ?",
                                            v4);
                    assertThat(v4Ready.get("status")).isEqualTo("ready");
                    assertThat(v4Ready.get("error_code")).isNull();
                    assertThat(v4Ready.get("completed_at")).isNotNull();

                    // 5. v5 失败后发布 v6，不能再重试旧失败版本 v5（避免覆盖当前版本 v6）
                    ctx.embeddingServer().setAlwaysFail(true, 400);
                    String v5Fail =
                            replaceTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    docId,
                                    "Fifth version fails",
                                    "k-rep-4");
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", v5Fail, "failed");

                    ctx.embeddingServer().setAlwaysFail(false, 200);
                    String v6Ok =
                            replaceTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    docId,
                                    "Sixth version succeeds",
                                    "k-rep-5");
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", v6Ok, "done");
                    assertDocumentPointers(ctx.jdbc(), docId, v6Ok, null);

                    ctx.mockMvc()
                            .perform(
                                    post(
                                                    "/api/v1/knowledge-bases/"
                                                            + kb.id()
                                                            + "/documents/"
                                                            + docId
                                                            + "/versions/"
                                                            + v5Fail
                                                            + "/retry")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isUnprocessableEntity());
                    assertDocumentPointers(ctx.jdbc(), docId, v6Ok, null);
                });
    }

    @Test
    void retryAfterStagedChunks_preservesChunkCountAndWarnings() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_life_stage",
                false,
                null,
                ctx -> {
                    AuthContext auth =
                            KnowledgeIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "StagedKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    AtomicBoolean failUpsert = new AtomicBoolean(true);
                    QdrantClient faultQdrant = new UpsertFaultQdrantClient(ctx, failUpsert);
                    KnowledgeWorkerScheduler worker = ctx.workerWith(faultQdrant, null, null, null);
                    worker.start();
                    try {
                        String docId =
                                createTextDoc(
                                        ctx.mockMvc(),
                                        auth,
                                        kb.id(),
                                        "StagedDoc",
                                        "Chunk reuse content",
                                        "k-stage-1");
                        String verId = latestVersionId(ctx.jdbc(), docId);
                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "ingest", verId, "failed");

                        ctx.jdbc()
                                .update(
                                        "UPDATE knowledge_document_versions SET warnings ="
                                                + " '[\"ocr_low_confidence\"]'::jsonb WHERE id = ?",
                                        verId);

                        failUpsert.set(false);
                        ctx.mockMvc()
                                .perform(
                                        post(
                                                        "/api/v1/knowledge-bases/"
                                                                + kb.id()
                                                                + "/documents/"
                                                                + docId
                                                                + "/versions/"
                                                                + verId
                                                                + "/retry")
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        auth))
                                .andExpect(status().isAccepted());

                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "ingest", verId, "done");
                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "index_cleanup", "ver:" + verId, "done");

                        Map<String, Object> readyVer =
                                ctx.jdbc()
                                        .queryForMap(
                                                "SELECT status, chunk_count, warnings::text AS"
                                                        + " warnings FROM"
                                                        + " knowledge_document_versions WHERE id ="
                                                        + " ?",
                                                verId);
                        assertThat(readyVer.get("status")).isEqualTo("ready");
                        assertThat(((Number) readyVer.get("chunk_count")).intValue()).isEqualTo(1);
                        assertThat((String) readyVer.get("warnings"))
                                .contains("ocr_low_confidence");
                    } finally {
                        worker.stop();
                    }
                });
    }

    @Test
    void expiredLeaseAtMaxAttempts_finalizesAndBlocksRetryUntilCleanupCompletes() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_life_oom",
                false,
                null,
                ctx -> {
                    AuthContext auth =
                            KnowledgeIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "OomKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    List<String> qdrantEvents = Collections.synchronizedList(new ArrayList<>());
                    CountDownLatch cleanupEntered = new CountDownLatch(1);
                    CountDownLatch allowCleanupFinish = new CountDownLatch(1);
                    QdrantClient gatedQdrant =
                            new DeleteGateQdrantClient(
                                    ctx, qdrantEvents, cleanupEntered, allowCleanupFinish);
                    KnowledgeWorkerScheduler worker = ctx.workerWith(gatedQdrant, null, null, null);

                    // 1. 创建文档，先不启动调度器，手动模拟该版本在 attempt=3 时租约过期（如 OOM）
                    String docId =
                            createTextDoc(
                                    ctx.mockMvc(),
                                    auth,
                                    kb.id(),
                                    "OomDoc",
                                    "OOM version content",
                                    "k-oom-1");
                    String verId = latestVersionId(ctx.jdbc(), docId);
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_jobs SET status='processing',"
                                            + " attempt_count=3, execution_epoch=3,"
                                            + " lease_expires_at=now() - interval '1 minute'"
                                            + " WHERE target_id=?",
                                    verId);

                    // 2. 触发 claimNextJob：达到 MAX_ATTEMPTS 后直接终态失败 + 清空 pending_version_id + 登记 index_cleanup
                    assertThat(worker.claimNextJob()).isNull();

                    assertDocumentPointers(ctx.jdbc(), docId, null, null);
                    Map<String, Object> jobRow =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code, lease_expires_at FROM"
                                                    + " knowledge_jobs WHERE kind='ingest' AND"
                                                    + " target_id=?",
                                            verId);
                    assertThat(jobRow.get("status")).isEqualTo("failed");
                    assertThat(jobRow.get("error_code")).isEqualTo("knowledge_lease_exhausted");
                    assertThat(jobRow.get("lease_expires_at")).isNull();

                    Map<String, Object> verRow =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code FROM"
                                                    + " knowledge_document_versions WHERE id=?",
                                            verId);
                    assertThat(verRow.get("status")).isEqualTo("failed");
                    assertThat(verRow.get("error_code")).isEqualTo("knowledge_lease_exhausted");

                    Integer cleanupCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT count(*) FROM knowledge_jobs WHERE"
                                                    + " kind='index_cleanup' AND target_id=? AND"
                                                    + " status='queued'",
                                            Integer.class,
                                            "ver:" + verId);
                    assertThat(cleanupCount).isEqualTo(1);

                    // 3. 在后台执行 index_cleanup 并卡在 qdrant.delete 上，同时发起手动重试
                    worker.start();
                    try {
                        assertThat(cleanupEntered.await(10, TimeUnit.SECONDS)).isTrue();

                        ctx.mockMvc()
                                .perform(
                                        post(
                                                        "/api/v1/knowledge-bases/"
                                                                + kb.id()
                                                                + "/documents/"
                                                                + docId
                                                                + "/versions/"
                                                                + verId
                                                                + "/retry")
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        auth))
                                .andExpect(status().isAccepted());

                        // 4. 清理尚未完成期间，重试的 ingest 任务必须处于等待状态，不能被抢占或写入 Qdrant
                        Thread.sleep(1200);
                        String retryIngestState =
                                ctx.jdbc()
                                        .queryForObject(
                                                "SELECT status FROM knowledge_jobs WHERE"
                                                        + " kind='ingest' AND target_id=? ORDER BY"
                                                        + " created_at DESC LIMIT 1",
                                                String.class,
                                                verId);
                        assertThat(retryIngestState).isEqualTo("queued");
                        assertThat(qdrantEvents).containsExactly("delete");

                        // 5. 放行清理任务后，先完成 delete，再执行重试写入 upsert，最终版本发布成功
                        allowCleanupFinish.countDown();
                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "index_cleanup", "ver:" + verId, "done");
                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "ingest", verId, "done");

                        assertDocumentPointers(ctx.jdbc(), docId, verId, null);
                        assertThat(qdrantEvents).containsExactly("delete", "upsert");
                    } finally {
                        allowCleanupFinish.countDown();
                        worker.stop();
                    }
                });
    }

    private static final class UpsertFaultQdrantClient extends QdrantClient {

        private final AtomicBoolean failUpsert;

        UpsertFaultQdrantClient(KnowledgeContext ctx, AtomicBoolean failUpsert) {
            super(
                    ctx.properties().getQdrant(),
                    ctx.properties().getEmbedding(),
                    ctx.okHttpClient());
            this.failUpsert = failUpsert;
        }

        @Override
        public void upsert(List<IndexPoint> points) {
            if (failUpsert.get()) {
                throw new RuntimeException("simulated_qdrant_fatal");
            }
            super.upsert(points);
        }
    }

    private static final class DeleteGateQdrantClient extends QdrantClient {

        private final List<String> events;
        private final CountDownLatch cleanupEntered;
        private final CountDownLatch allowCleanupFinish;

        DeleteGateQdrantClient(
                KnowledgeContext ctx,
                List<String> events,
                CountDownLatch cleanupEntered,
                CountDownLatch allowCleanupFinish) {
            super(
                    ctx.properties().getQdrant(),
                    ctx.properties().getEmbedding(),
                    ctx.okHttpClient());
            this.events = events;
            this.cleanupEntered = cleanupEntered;
            this.allowCleanupFinish = allowCleanupFinish;
        }

        @Override
        public void delete(String field, String value) {
            if ("version_id".equals(field)) {
                events.add("delete");
                cleanupEntered.countDown();
                try {
                    assertThat(allowCleanupFinish.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
            super.delete(field, value);
        }

        @Override
        public void upsert(List<IndexPoint> points) {
            events.add("upsert");
            super.upsert(points);
        }
    }

    private static String createTextDoc(
            MockMvc mvc,
            AuthContext auth,
            String baseId,
            String title,
            String text,
            String idempotencyKey)
            throws Exception {
        MvcResult result =
                mvc.perform(
                                post("/api/v1/knowledge-bases/" + baseId + "/documents/text")
                                        .header("Idempotency-Key", idempotencyKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                JSON.writeValueAsString(
                                                        Map.of("title", title, "text", text)))
                                        .requestAttr(
                                                AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                        .andExpect(status().isAccepted())
                        .andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        return body.path("document_id").asText();
    }

    private static String replaceTextDoc(
            MockMvc mvc,
            AuthContext auth,
            String baseId,
            String docId,
            String text,
            String idempotencyKey)
            throws Exception {
        MvcResult result =
                mvc.perform(
                                post(
                                                "/api/v1/knowledge-bases/"
                                                        + baseId
                                                        + "/documents/"
                                                        + docId
                                                        + "/versions/text")
                                        .header("Idempotency-Key", idempotencyKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                JSON.writeValueAsString(
                                                        Map.of("title", "Doc1", "text", text)))
                                        .requestAttr(
                                                AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                        .andExpect(status().isAccepted())
                        .andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        return body.path("version_id").asText();
    }

    private static String latestVersionId(JdbcTemplate jdbc, String docId) {
        return jdbc.queryForObject(
                "SELECT id FROM knowledge_document_versions WHERE document_id = ? ORDER BY"
                        + " created_at DESC LIMIT 1",
                String.class,
                docId);
    }

    private static void assertDocumentPointers(
            JdbcTemplate jdbc, String docId, String expectedActive, String expectedPending) {
        Map<String, Object> row =
                jdbc.queryForMap(
                        "SELECT active_version_id, pending_version_id FROM knowledge_documents"
                                + " WHERE id = ?",
                        docId);
        assertThat(row.get("active_version_id")).isEqualTo(expectedActive);
        assertThat(row.get("pending_version_id")).isEqualTo(expectedPending);
    }

    private static void assertJobFieldsCleared(
            JdbcTemplate jdbc, String targetId, String expectedState, boolean expectErrorNull) {
        Map<String, Object> row =
                jdbc.queryForMap(
                        "SELECT status, lease_expires_at, error_code FROM knowledge_jobs WHERE"
                                + " kind='ingest' AND target_id=? ORDER BY created_at DESC LIMIT"
                                + " 1",
                        targetId);
        assertThat(row.get("status")).isEqualTo(expectedState);
        assertThat(row.get("lease_expires_at")).isNull();
        if (expectErrorNull) {
            assertThat(row.get("error_code")).isNull();
        }
    }
}
