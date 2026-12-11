package com.athena.memory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.athena.config.AthenaProperties;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.service.MemoryIndexService.ReconcileResult;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class MemoryIndexReconcileTest {

    @Test
    void reconcileOrphanVectors_deletesOnlyPointsMissingFromPostgres() {
        List<List<String>> deletedPointBatches = new ArrayList<>();
        AthenaProperties props = new AthenaProperties();
        props.getQdrant().setUrl("http://127.0.0.1:6333");
        props.getQdrant().setMemoryCollection("athena_memories_test");

        MemoryQdrantClient qdrant =
                new MemoryQdrantClient(props, new OkHttpClient()) {
                    @Override
                    public ScrollPage scrollPoints(String offset, int limit) {
                        if (offset == null) {
                            return new ScrollPage(
                                    List.of(
                                            new ScrolledMemoryPoint("pt_1", "umem_alive"),
                                            new ScrolledMemoryPoint("pt_2", "umem_orphan"),
                                            new ScrolledMemoryPoint("pt_3", "")),
                                    "page_2");
                        }
                        return new ScrollPage(
                                List.of(new ScrolledMemoryPoint("pt_4", "umem_eval_isolated")),
                                null);
                    }

                    @Override
                    public void deleteByPointIds(List<String> pointIds) {
                        deletedPointBatches.add(List.copyOf(pointIds));
                    }
                };

        UserMemoryMapper memoryMapper =
                (UserMemoryMapper)
                        Proxy.newProxyInstance(
                                UserMemoryMapper.class.getClassLoader(),
                                new Class<?>[] {UserMemoryMapper.class},
                                (proxy, method, args) -> {
                                    if ("selectList".equals(method.getName())) {
                                        UserMemoryEntity alive = new UserMemoryEntity();
                                        alive.setId("umem_alive");
                                        return List.of(alive);
                                    }
                                    return null;
                                });

        MemoryIndexService service =
                new MemoryIndexService(
                        qdrant,
                        mock(com.athena.knowledge.client.RemoteEmbeddingClient.class),
                        new com.athena.knowledge.pipeline.ChineseTokenizer());
        ReconcileResult result = service.reconcileOrphanVectors(memoryMapper, 100, 10);

        assertThat(result.scanned()).isEqualTo(4);
        assertThat(result.deletedOrphans()).isEqualTo(3);
        assertThat(deletedPointBatches)
                .containsExactly(List.of("pt_2", "pt_3"), List.of("pt_4"));
    }
}
