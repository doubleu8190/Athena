package com.athena.memory.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.memory.MemoryIntegrationTestSupport;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.memory.client.MemoryQdrantClient.ScrolledMemoryPoint;
import com.athena.memory.service.MemoryIndexService.ReconcileResult;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MemoryIndexReconcileTest {

    private static final int DIMENSIONS = 8;
    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");

    @Test
    void reconcileOrphanVectors_deletesOnlyPointsMissingFromPostgres() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_reconcile",
                pg ->
                        MemoryIntegrationTestSupport.withIsolatedQdrant(
                                "mem_reconcile",
                                DIMENSIONS,
                                qdrant -> {
                                    MemoryIntegrationTestSupport.seedUser(pg, "u1", NOW);
                                    Timestamp ts = Timestamp.from(NOW);
                                    // 仅 umem_alive 是正式存活记忆；umem_eval_isolated 属于评测隔离记忆
                                    pg.jdbc()
                                            .update(
                                                    "INSERT INTO user_memories (id, user_id, scope,"
                                                            + " category, pinned, content, source,"
                                                            + " eval_trial_id, created_at,"
                                                            + " updated_at) VALUES (?, 'u1',"
                                                            + " 'personal', 'fact', false, ?,"
                                                            + " 'manual', NULL, ?, ?)",
                                                    "umem_alive",
                                                    "存活记忆",
                                                    ts,
                                                    ts);
                                    pg.jdbc()
                                            .update(
                                                    "INSERT INTO user_memories (id, user_id, scope,"
                                                            + " category, pinned, content, source,"
                                                            + " eval_trial_id, created_at,"
                                                            + " updated_at) VALUES (?, 'u1',"
                                                            + " 'personal', 'fact', false, ?,"
                                                            + " 'manual', 'trial_1', ?, ?)",
                                                    "umem_eval_isolated",
                                                    "评测隔离记忆",
                                                    ts,
                                                    ts);

                                    MemoryQdrantClient client = qdrant.qdrantClient();
                                    client.upsert(
                                            new MemoryPoint(
                                                    "umem_alive",
                                                    "u1",
                                                    "personal",
                                                    null,
                                                    "fact",
                                                    false,
                                                    "存活记忆",
                                                    MemoryIntegrationTestSupport
                                                            .deterministicVector(
                                                                    "存活记忆", DIMENSIONS)));
                                    client.upsert(
                                            new MemoryPoint(
                                                    "umem_orphan",
                                                    "u1",
                                                    "personal",
                                                    null,
                                                    "fact",
                                                    false,
                                                    "孤儿记忆",
                                                    MemoryIntegrationTestSupport
                                                            .deterministicVector(
                                                                    "孤儿记忆", DIMENSIONS)));
                                    client.upsert(
                                            new MemoryPoint(
                                                    "umem_eval_isolated",
                                                    "u1",
                                                    "personal",
                                                    null,
                                                    "fact",
                                                    false,
                                                    "评测隔离记忆",
                                                    MemoryIntegrationTestSupport
                                                            .deterministicVector(
                                                                    "评测隔离记忆", DIMENSIONS)));
                                    qdrant.upsertRawPoint(
                                            UUID.randomUUID().toString(),
                                            MemoryIntegrationTestSupport.deterministicVector(
                                                    "blank", DIMENSIONS),
                                            Map.of(
                                                    "memory_id",
                                                    "",
                                                    "user_id",
                                                    "u1",
                                                    "scope",
                                                    "personal"));

                                    MemoryIndexService service =
                                            MemoryIntegrationTestSupport.createIndexService(
                                                    qdrant, DIMENSIONS, null);
                                    try {
                                        // batchSize = 2，验证真实 Qdrant 多页 scroll 对账
                                        ReconcileResult result =
                                                service.reconcileOrphanVectors(
                                                        pg.memoryMapper(), 100, 2);

                                        assertThat(result.scanned()).isEqualTo(4);
                                        assertThat(result.deletedOrphans()).isEqualTo(3);

                                        ScrollPage remaining = client.scrollPoints(null, 50);
                                        assertThat(remaining.points())
                                                .extracting(ScrolledMemoryPoint::memoryId)
                                                .containsExactly("umem_alive");
                                    } finally {
                                        service.shutdown();
                                    }
                                }));
    }
}
