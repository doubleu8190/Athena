package com.athena.memory.store;

import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreItem;
import com.athena.common.store.StoreSearchHit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.memory.store.GraphStoreVectorIndex.ScoredRef;
import com.athena.storage.ObjectStorageService;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class GraphStoreAndArtifactPgIntegrationTest {

    @Test
    void artifactStoreDeduplicatesBySha256AndOffloadsLargePayloadToObjectStorage() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_artifact_store",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph graph = new StateGraphBuilder()
                            .channel(LastValueChannel.of("v", String.class, ""))
                            .addNode("a", (s, c) -> StateUpdate.empty())
                            .addEdge("a", GraphConstants.END)
                            .entryPoint("a")
                            .compile("gv_art_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    ConcurrentHashMap<String, byte[]> blobs = new ConcurrentHashMap<>();
                    ObjectStorageService inMemoryStorage =
                            new ObjectStorageService(com.athena.config.properties.StorageProperties.defaults()) {
                                @Override
                                public void putBytes(String objectKey, byte[] data, String contentType) {
                                    blobs.put(objectKey, data);
                                }

                                @Override
                                public InputStream getStream(String objectKey) {
                                    return new ByteArrayInputStream(blobs.get(objectKey));
                                }
                            };

                    GraphArtifactStore store = new GraphArtifactStore(ctx.graphArtifactMapper(), inMemoryStorage, 256);
                    ArtifactRef inline1 = store.storeText(seed.threadId(), "short payload", "text/plain", 64);
                    ArtifactRef inline2 = store.storeText(seed.threadId(), "short payload", "text/plain", 64);
                    assertEquals(inline1.artifactId(), inline2.artifactId());
                    assertEquals("short payload", store.readText(seed.threadId(), inline1.artifactId()).orElseThrow());

                    String large = "X".repeat(600);
                    ArtifactRef offloaded = store.storeText(seed.threadId(), large, "text/plain", 40);
                    assertEquals(1, blobs.size());
                    assertEquals(large, store.readText(seed.threadId(), offloaded.artifactId()).orElseThrow());
                });
    }

    @Test
    void graphStoreEnforcesNamespaceAclAndSupportsHybridRrfSearch() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_store_acl",
                ctx -> {
                    GraphStoreVectorIndex stubVectorIndex = new GraphStoreVectorIndex() {
                        @Override
                        public List<ScoredRef> search(String namespacePrefix, String query, int topK) {
                            return List.of(
                                    new ScoredRef("org/acme/dept/hr", "payroll_rule", 0.92),
                                    new ScoredRef("org/acme/user/u1/memories", "pref_lang", 0.88));
                        }

                        @Override
                        public String upsert(String namespacePath, String itemKey, String searchText) {
                            return "vec_" + itemKey;
                        }
                    };

                    PostgresGraphStore store = new PostgresGraphStore(ctx.graphStoreItemMapper(), stubVectorIndex);
                    StoreAccessContext owner = StoreAccessContext.user("u1", "acme", Set.of("hr"), Set.of("member"));
                    StoreAccessContext peer = StoreAccessContext.user("u2", "acme", Set.of("sales"), Set.of("member"));
                    StoreAccessContext hrPeer = StoreAccessContext.user("u3", "acme", Set.of("hr"), Set.of("member"));
                    StoreAccessContext admin = StoreAccessContext.superAdmin("sa", "acme");

                    StoreItem saved = store.put(
                            List.of("org", "acme", "user", "u1", "memories"),
                            "pref_lang",
                            Map.of("content", "使用中文输出技术报告"),
                            Map.of("category", "preference"),
                            Map.of("owner_id", "u1"));
                    assertEquals("vec_pref_lang", saved.embeddingRef());

                    store.put(
                            List.of("org", "acme", "dept", "hr"),
                            "payroll_rule",
                            Map.of("content", "薪酬复核需财务主管审批"),
                            Map.of("category", "policy"),
                            Map.of("department_ids", List.of("hr")));
                    store.put(
                            List.of("org", "acme", "company"),
                            "security_notice",
                            Map.of("content", "全员安全公告"),
                            Map.of("category", "notice"),
                            Map.of("visibility", "company"));

                    assertTrue(store.get(List.of("org", "acme", "user", "u1", "memories"), "pref_lang", owner).isPresent());
                    assertTrue(store.get(List.of("org", "acme", "user", "u1", "memories"), "pref_lang", peer).isEmpty());
                    assertTrue(store.get(List.of("org", "acme", "dept", "hr"), "payroll_rule", hrPeer).isPresent());
                    assertTrue(store.get(List.of("org", "acme", "dept", "hr"), "payroll_rule", peer).isEmpty());
                    assertTrue(store.get(List.of("org", "acme", "company"), "security_notice", peer).isPresent());
                    assertTrue(store.get(List.of("org", "acme", "user", "u1", "memories"), "pref_lang", admin).isPresent());

                    List<StoreSearchHit> hits = store.search(
                            List.of("org", "acme"),
                            "薪酬",
                            Map.of(),
                            5,
                            owner);
                    assertFalse(hits.isEmpty());
                    assertEquals("payroll_rule", hits.getFirst().item().key());

                    assertFalse(store.delete(List.of("org", "acme", "user", "u1", "memories"), "pref_lang", peer));
                    assertTrue(store.delete(List.of("org", "acme", "user", "u1", "memories"), "pref_lang", owner));
                    assertEquals(
                            Optional.empty(),
                            store.get(List.of("org", "acme", "user", "u1", "memories"), "pref_lang", owner));
                });
    }
}
