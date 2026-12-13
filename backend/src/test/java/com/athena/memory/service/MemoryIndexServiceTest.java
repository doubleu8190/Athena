package com.athena.memory.service;




import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.MemoryCategory;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.preference.entity.UserMemoryEntity;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class MemoryIndexServiceTest {

    @Test
    void deleteAfterIndexCancelsStaleUpsert() throws Exception {
        MemoryQdrantClient qdrant = mock(MemoryQdrantClient.class);
        RemoteEmbeddingClient embedding = mock(RemoteEmbeddingClient.class);
        when(embedding.isConfigured()).thenReturn(true);
        when(embedding.embed(anyList())).thenReturn(List.of(new float[] {0.1f, 0.2f}));

        MemoryIndexService indexService =
                new MemoryIndexService(qdrant, embedding, new ChineseTokenizer());
        try {
            UserMemoryEntity entity = new UserMemoryEntity();
            entity.setId("umem_race");
            entity.setUserId("u1");
            entity.setScope(MemoryScope.PERSONAL);
            entity.setCategory(MemoryCategory.FACT);
            entity.setPinned(false);
            entity.setContent("测试竞态记忆");
            entity.setSource(UserMemorySource.MANUAL);
            entity.setCreatedAt(Instant.now());
            entity.setUpdatedAt(Instant.now());

            indexService.indexMemoryAsync(entity);
            indexService.deleteMemoryAsync("umem_race");
            indexService.awaitPendingWritesForTest();

            verify(qdrant, never()).upsert(any());
            verify(qdrant).deleteByMemoryId("umem_race");
        } finally {
            indexService.shutdown();
        }
    }
}
