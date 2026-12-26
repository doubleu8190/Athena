package com.athena.memory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.MemoryIntegrationTestSupport;
import com.athena.memory.MemoryIntegrationTestSupport.DeterministicEmbeddingPort;
import com.athena.memory.MemoryIntegrationTestSupport.PgContext;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.memory.client.MemoryQdrantClient.ScrolledMemoryPoint;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class MemoryServiceTest {

    private static final int DIMENSIONS = 8;
    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static MemoryService createService(PgContext pg, MemoryIndexService indexService) {
        MemoryRepository repo = new MemoryRepository(
                pg.memoryMapper(), pg.profileMapper(), new com.athena.org.service.UserLookupService(pg.userMapper()), pg.projectMapper());
        MemoryGraphStoreSync sync = new MemoryGraphStoreSync(null, repo);
        MemoryRetrievalService retrieval = new MemoryRetrievalService(repo, sync, indexService);
        return new MemoryService(
                repo,
                sync,
                retrieval,
                new MemoryPromptRenderer(),
                indexService,
                FIXED_CLOCK);
    }

    @Test
    void saveMemory_deduplicatesWithinScopeAndEnforcesProjectOwnership() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_save",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_save",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIntegrationTestSupport.seedUser(pg, "u2", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_1", "u1", "Q4 财报", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_other", "u2", "他人项目", NOW);

                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);

                                        // 项目不存在或不属于用户时拒绝
                                        assertThatThrownBy(
                                                        () ->
                                                                service.saveMemory(
                                                                        "u1",
                                                                        "项目口径",
                                                                        "project",
                                                                        "proj_other",
                                                                        "decision",
                                                                        false,
                                                                        UserMemorySource.MANUAL,
                                                                        null, null))
                                                .isInstanceOf(DomainException.class)
                                                .hasMessage("project_not_found")
                                                .extracting(e -> ((DomainException) e).getStatus())
                                                .isEqualTo(HttpStatus.NOT_FOUND);

                                        // 个人作用域精确去重返回 UNCHANGED
                                        SaveMemoryOutcome first =
                                                service.saveMemory(
                                                        "u1",
                                                        "默认用中文回复",
                                                        "personal",
                                                        null,
                                                        "preference",
                                                        true,
                                                        UserMemorySource.MANUAL,
                                                        null, null);
                                        assertThat(first.status())
                                                .isEqualTo(SaveMemoryStatus.CREATED);

                                        SaveMemoryOutcome dup =
                                                service.saveMemory(
                                                        "u1",
                                                        "  默认用中文回复  ",
                                                        "personal",
                                                        null,
                                                        "preference",
                                                        true,
                                                        UserMemorySource.CHAT_EXPLICIT,
                                                        "sess_1", null);
                                        assertThat(dup.status())
                                                .isEqualTo(SaveMemoryStatus.UNCHANGED);
                                        assertThat(dup.memory().id()).isEqualTo(first.memory().id());

                                        // 正常创建项目记忆并异步索引至真实 Qdrant
                                        SaveMemoryOutcome created =
                                                service.saveMemory(
                                                        "u1",
                                                        "金额统一用万元",
                                                        "project",
                                                        "proj_1",
                                                        "decision",
                                                        true,
                                                        UserMemorySource.CHAT_EXPLICIT,
                                                        "sess_1", null);
                                        assertThat(created.status())
                                                .isEqualTo(SaveMemoryStatus.CREATED);
                                        assertThat(created.memory().scope())
                                                .isEqualTo(MemoryScope.PROJECT);
                                        assertThat(created.memory().projectId())
                                                .isEqualTo("proj_1");
                                        assertThat(created.memory().projectName())
                                                .isEqualTo("Q4 财报");

                                        indexService.awaitPendingWritesForTest();
                                        ScrollPage indexed =
                                                qdrant.qdrantClient().scrollPoints(null, 50);
                                        assertThat(indexed.points())
                                                .extracting(ScrolledMemoryPoint::memoryId)
                                                .containsExactlyInAnyOrder(
                                                        first.memory().id(), created.memory().id());
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void saveMemory_enforcesPinnedQuota() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_quota",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_quota",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    Timestamp ts = Timestamp.from(NOW);
                                    for (int i = 0; i < MemoryModels.MAX_PINNED_PER_SCOPE; i++) {
                                        pg.jdbc()
                                                .update(
                                                        "INSERT INTO user_memories (id, user_id,"
                                                                + " scope, category, pinned,"
                                                                + " content, source, created_at,"
                                                                + " updated_at) VALUES (?, 'u1',"
                                                                + " 'personal', 'preference', true,"
                                                                + " ?, 'manual', ?, ?)",
                                                        "umem_pin_" + i,
                                                        "常驻偏好 " + i,
                                                        ts,
                                                        ts);
                                    }
                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        assertThatThrownBy(
                                                        () ->
                                                                service.saveMemory(
                                                                        "u1",
                                                                        "超出上限的常驻偏好",
                                                                        "personal",
                                                                        null,
                                                                        "preference",
                                                                        true,
                                                                        UserMemorySource.MANUAL,
                                                                        null, null))
                                                .isInstanceOf(DomainException.class)
                                                .hasMessage("memory_pinned_limit_reached")
                                                .extracting(e -> ((DomainException) e).getStatus())
                                                .isEqualTo(HttpStatus.CONFLICT);
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void searchMemories_usesQdrantOrderAndFallsBackToPostgresOnDegraded() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_search",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_search",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_1", "u1", "Q4 财报", NOW);

                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        SaveMemoryOutcome m1 =
                                                service.saveMemory(
                                                        "u1",
                                                        "财报格式",
                                                        "personal",
                                                        null,
                                                        "fact",
                                                        false,
                                                        UserMemorySource.MANUAL,
                                                        null, null);
                                        SaveMemoryOutcome m2 =
                                                service.saveMemory(
                                                        "u1",
                                                        "Q4 财报口径",
                                                        "project",
                                                        "proj_1",
                                                        "decision",
                                                        false,
                                                        UserMemorySource.MANUAL,
                                                        null, null);
                                        indexService.awaitPendingWritesForTest();

                                        SearchMemoriesOutcome hit =
                                                service.searchMemories(
                                                        "u1",
                                                        "proj_1",
                                                        "财报",
                                                        "all",
                                                        null,
                                                        null,
                                                        8,
                                                        4000,
                                                        false, null);
                                        assertThat(hit.degraded()).isFalse();
                                        assertThat(hit.items())
                                                .extracting(UserMemoryResponse::id)
                                                .containsExactlyInAnyOrder(
                                                        m1.memory().id(), m2.memory().id());

                                        // 降级路径：Qdrant 异常时自动回退 Postgres LIKE 查询
                                        QdrantProperties brokenQdrant = TestProperties.qdrant()
                                                .url(qdrant.baseUrl() + "/invalid_path")
                                                .memoryCollection("broken_col")
                                                .timeoutSeconds(2)
                                                .build();
                                        EmbeddingProperties brokenEmbedding = TestProperties.embedding()
                                                .dimensions(DIMENSIONS)
                                                .build();
                                        MemoryIndexService degradedIndex =
                                                new MemoryIndexService(
                                                        new MemoryQdrantClient(
                                                                brokenQdrant, brokenEmbedding, qdrant.http()),
                                                        new DeterministicEmbeddingPort(DIMENSIONS),
                                                        new ChineseTokenizer());
                                        try {
                                            MemoryService degradedService =
                                                    createService(pg, degradedIndex);
                                            SearchMemoriesOutcome degraded =
                                                    degradedService.searchMemories(
                                                            "u1",
                                                            "proj_1",
                                                            "Q4 财报口径",
                                                            "all",
                                                            null,
                                                            null,
                                                            8,
                                                            2000,
                                                            false, null);
                                            assertThat(degraded.degraded()).isTrue();
                                            assertThat(degraded.fallbackReason())
                                                    .isEqualTo("qdrant_or_embedding_degraded");
                                            assertThat(degraded.items())
                                                    .extracting(UserMemoryResponse::id)
                                                    .contains(m2.memory().id());
                                        } finally {
                                            degradedIndex.shutdown();
                                        }

                                        // Qdrant 健康但未命中存量记忆时，由 Postgres 补齐并触发自愈索引
                                        Timestamp ts = Timestamp.from(NOW);
                                        pg.jdbc()
                                                .update(
                                                        "INSERT INTO user_memories (id, user_id,"
                                                                + " scope, category, pinned,"
                                                                + " content, source, created_at,"
                                                                + " updated_at) VALUES (?, 'u1',"
                                                                + " 'personal', 'preference', true,"
                                                                + " ?, 'manual', ?, ?)",
                                                        "m_legacy",
                                                        "未索引旧记忆",
                                                        ts,
                                                        ts);

                                        SearchMemoriesOutcome healed =
                                                service.searchMemories(
                                                        "u1",
                                                        "proj_1",
                                                        "未索引",
                                                        "all",
                                                        null,
                                                        true,
                                                        8,
                                                        4000,
                                                        false, null);
                                        assertThat(healed.degraded()).isFalse();
                                        assertThat(healed.items())
                                                .extracting(UserMemoryResponse::id)
                                                .containsExactly("m_legacy");

                                        indexService.awaitPendingWritesForTest();
                                        ScrollPage healedPoints =
                                                qdrant.qdrantClient().scrollPoints(null, 50);
                                        assertThat(healedPoints.points())
                                                .extracting(ScrolledMemoryPoint::memoryId)
                                                .contains("m_legacy");
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void searchMemories_filtersStaleQdrantCandidatesByCategoryAndPinnedInPostgres()
            throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_stale",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_stale",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        String memoryId =
                                                service.saveMemory(
                                                                "u1",
                                                                "预算审批口径说明",
                                                                "personal",
                                                                null,
                                                                "fact",
                                                                true,
                                                                UserMemorySource.MANUAL,
                                                                null, null)
                                                        .memory()
                                                        .id();
                                        indexService.awaitPendingWritesForTest();

                                        // 模拟 Qdrant 异步刷新滞后：直接改库将分类由 fact 改为 preference、置顶由 true 改为 false
                                        pg.jdbc()
                                                .update(
                                                        "UPDATE user_memories SET category = 'preference',"
                                                                + " pinned = false WHERE id = ?",
                                                        memoryId);

                                        SearchMemoriesOutcome staleCategory =
                                                service.searchMemories(
                                                        "u1",
                                                        null,
                                                        "预算审批口径",
                                                        "personal",
                                                        "fact",
                                                        null,
                                                        8,
                                                        4000,
                                                        false, null);
                                        assertThat(staleCategory.degraded()).isFalse();
                                        assertThat(staleCategory.items()).isEmpty();

                                        SearchMemoriesOutcome stalePinned =
                                                service.searchMemories(
                                                        "u1",
                                                        null,
                                                        "预算审批口径",
                                                        "personal",
                                                        null,
                                                        true,
                                                        8,
                                                        4000,
                                                        false, null);
                                        assertThat(stalePinned.degraded()).isFalse();
                                        assertThat(stalePinned.items()).isEmpty();

                                        SearchMemoriesOutcome freshMatched =
                                                service.searchMemories(
                                                        "u1",
                                                        null,
                                                        "预算审批口径",
                                                        "personal",
                                                        "preference",
                                                        false,
                                                        8,
                                                        4000,
                                                        false, null);
                                        assertThat(freshMatched.items())
                                                .extracting(UserMemoryResponse::id)
                                                .containsExactly(memoryId);
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void listMemories_handlesPersonalMemoriesWithoutNpeWhenNoProjects() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_list",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_list",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        service.saveMemory(
                                                "u1",
                                                "个人偏好",
                                                "personal",
                                                null,
                                                "preference",
                                                true,
                                                UserMemorySource.MANUAL,
                                                null, null);

                                        UserMemoryListResponse list =
                                                service.listMemories(
                                                        "u1", null, null, null, null, null, 1, 20);
                                        assertThat(list.items()).hasSize(1);
                                        assertThat(list.total()).isEqualTo(1);
                                        assertThat(list.pinnedCount()).isEqualTo(1);
                                        assertThat(list.items().get(0).projectName()).isNull();
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void contextUpdateAndDelete_enforcesCurrentProjectBoundary() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_ctx",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_ctx",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_1", "u1", "项目一", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_2", "u1", "项目二", NOW);

                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        String memoryId =
                                                service.saveMemory(
                                                                "u1",
                                                                "项目1事实",
                                                                "project",
                                                                "proj_1",
                                                                "fact",
                                                                false,
                                                                UserMemorySource.MANUAL,
                                                                null, null)
                                                        .memory()
                                                        .id();
                                        indexService.awaitPendingWritesForTest();

                                        // 无项目会话或跨项目会话禁止修改/删除 proj_1 的记忆
                                        assertThatThrownBy(
                                                        () ->
                                                                service.updateMemoryInContext(
                                                                        "u1",
                                                                        null,
                                                                        null,
                                                                        memoryId,
                                                                        "篡改",
                                                                        null,
                                                                        null))
                                                .isInstanceOf(DomainException.class)
                                                .hasMessage("user_memory_not_found");
                                        assertThatThrownBy(
                                                        () ->
                                                                service.updateMemoryInContext(
                                                                        "u1",
                                                                        "proj_2",
                                                                        null,
                                                                        memoryId,
                                                                        "篡改",
                                                                        null,
                                                                        null))
                                                .isInstanceOf(DomainException.class)
                                                .hasMessage("user_memory_not_found");
                                        assertThatThrownBy(
                                                        () ->
                                                                service.deleteMemoryInContext(
                                                                        "u1", "proj_2", null, memoryId))
                                                .isInstanceOf(DomainException.class)
                                                .hasMessage("user_memory_not_found");

                                        // 同项目会话允许更新与删除
                                        UserMemoryResponse ok =
                                                service.updateMemoryInContext(
                                                        "u1", "proj_1", null, memoryId, "新事实", null, null);
                                        assertThat(ok.content()).isEqualTo("新事实");

                                        service.deleteMemoryInContext("u1", "proj_1", null, memoryId);
                                        indexService.awaitPendingWritesForTest();
                                        assertThat(pg.memoryMapper().selectById(memoryId)).isNull();
                                        assertThat(qdrant.qdrantClient().scrollPoints(null, 50).points())
                                                .isEmpty();
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void updateMemory_preservesUpdatedAtWhenOnlyPinnedOrCategoryChanges() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_upd",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_upd",
                                DIMENSIONS,
                                qdrant -> {
                                    Instant older = Instant.parse("2026-12-01T08:00:00Z");
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", older);
                                    Timestamp olderTs = Timestamp.from(older);
                                    pg.jdbc()
                                            .update(
                                                    "INSERT INTO user_memories (id, user_id, scope,"
                                                            + " category, pinned, content, source,"
                                                            + " created_at, updated_at) VALUES (?,"
                                                            + " 'u1', 'personal', 'fact', false, ?,"
                                                            + " 'manual', ?, ?)",
                                                    "umem_pin_test",
                                                    "预算上限 30 万",
                                                    olderTs,
                                                    olderTs);

                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);

                                        // 仅置顶或改分类不刷新 updated_at
                                        UserMemoryResponse pinnedOnly =
                                                service.updateMemory(
                                                        "u1",
                                                        "umem_pin_test",
                                                        null,
                                                        "decision",
                                                        true);
                                        assertThat(pinnedOnly.pinned()).isTrue();
                                        assertThat(pinnedOnly.category())
                                                .isEqualTo(MemoryCategory.DECISION);
                                        assertThat(pinnedOnly.updatedAt()).isEqualTo(older);

                                        // 仅当正文实际变化时才刷新 updated_at
                                        UserMemoryResponse contentChanged =
                                                service.updateMemory(
                                                        "u1",
                                                        "umem_pin_test",
                                                        "预算上限 50 万",
                                                        null,
                                                        null);
                                        assertThat(contentChanged.content())
                                                .isEqualTo("预算上限 50 万");
                                        assertThat(contentChanged.updatedAt()).isEqualTo(NOW);
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void buildMemoryPromptContext_rendersPinnedAndRecalledWithIdsAndRespectsDisabled()
            throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_prompt",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_prompt",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_1", "u1", "预算项目", NOW);
                                    Timestamp ts = Timestamp.from(NOW);
                                    pg.jdbc()
                                            .update(
                                                    "INSERT INTO user_work_profiles (user_id,"
                                                            + " memory_enabled, updated_at)"
                                                            + " VALUES ('u1', false, ?)",
                                                    ts);

                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        assertThat(
                                                        service.buildMemoryPromptContext(
                                                                "u1", "proj_1", "hello", null))
                                                .isNull();

                                        pg.jdbc()
                                                .update(
                                                        "UPDATE user_work_profiles SET"
                                                                + " memory_enabled = true WHERE"
                                                                + " user_id = 'u1'");

                                        String pinnedId =
                                                service.saveMemory(
                                                                "u1",
                                                                "先给结论",
                                                                "personal",
                                                                null,
                                                                "preference",
                                                                true,
                                                                UserMemorySource.MANUAL,
                                                                null, null)
                                                        .memory()
                                                        .id();
                                        String recalledId =
                                                service.saveMemory(
                                                                "u1",
                                                                "预算上限 50 万",
                                                                "project",
                                                                "proj_1",
                                                                "fact",
                                                                false,
                                                                UserMemorySource.MANUAL,
                                                                null, null)
                                                        .memory()
                                                        .id();
                                        indexService.awaitPendingWritesForTest();

                                        String ctx =
                                                service.buildMemoryPromptContext(
                                                        "u1", "proj_1", "预算多少", null);
                                        assertThat(ctx)
                                                .contains("<user_pinned_memories>")
                                                .contains("[" + pinnedId + " | 2026-12-09 18:00:00]")
                                                .contains("先给结论")
                                                .contains("<user_recalled_memories>")
                                                .contains(
                                                        "[" + recalledId + " | 2026-12-09 18:00:00]")
                                                .contains("预算上限 50 万");
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }

    @Test
    void deleteProjectMemories_cleansPostgresAndQdrant() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_svc_delproj",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_svc_delproj",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    MemoryIntegrationTestSupport.seedProject(
                                            pg, "proj_1", "u1", "待删项目", NOW);

                                    MemoryIndexService indexService =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        MemoryService service = createService(pg, indexService);
                                        String personalId =
                                                service.saveMemory(
                                                                "u1",
                                                                "个人常驻记忆",
                                                                "personal",
                                                                null,
                                                                "preference",
                                                                true,
                                                                UserMemorySource.MANUAL,
                                                                null, null)
                                                        .memory()
                                                        .id();
                                        String projectMemId =
                                                service.saveMemory(
                                                                "u1",
                                                                "项目专属记忆",
                                                                "project",
                                                                "proj_1",
                                                                "fact",
                                                                false,
                                                                UserMemorySource.MANUAL,
                                                                null, null)
                                                        .memory()
                                                        .id();
                                        indexService.awaitPendingWritesForTest();

                                        service.deleteProjectMemories("u1", "proj_1");
                                        indexService.awaitPendingWritesForTest();

                                        assertThat(pg.memoryMapper().selectById(projectMemId))
                                                .isNull();
                                        assertThat(pg.memoryMapper().selectById(personalId))
                                                .isNotNull();
                                        assertThat(qdrant.qdrantClient().scrollPoints(null, 50).points())
                                                .extracting(ScrolledMemoryPoint::memoryId)
                                                .containsExactly(personalId);
                                    } finally {
                                        indexService.shutdown();
                                    }
                                }));
    }
}
