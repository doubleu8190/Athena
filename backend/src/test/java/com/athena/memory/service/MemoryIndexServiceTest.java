package com.athena.memory.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.memory.MemoryIntegrationTestSupport;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MemoryIndexServiceTest {

    private static final int DIMENSIONS = 8;

    @Test
    void deleteAfterIndexCancelsStaleUpsert() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedQdrant(
                "mem_idx_race",
                DIMENSIONS,
                qdrant -> {
                    CountDownLatch embedEntered = new CountDownLatch(1);
                    CountDownLatch releaseEmbed = new CountDownLatch(1);
                    MemoryIndexService indexService =
                            MemoryIntegrationTestSupport.createIndexService(
                                    qdrant,
                                    DIMENSIONS,
                                    () -> {
                                        embedEntered.countDown();
                                        try {
                                            releaseEmbed.await(5, TimeUnit.SECONDS);
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                    });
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
                        assertThat(embedEntered.await(5, TimeUnit.SECONDS)).isTrue();
                        long epochAfterIndex = indexService.getMemoryEpoch("umem_race");
                        assertThat(epochAfterIndex).isEqualTo(1L);

                        indexService.deleteMemoryAsync("umem_race");
                        assertThat(indexService.getMemoryEpoch("umem_race"))
                                .isGreaterThan(epochAfterIndex);
                        assertThat(indexService.getTrackedMemoryEpochCount()).isEqualTo(1);

                        releaseEmbed.countDown();
                        indexService.awaitPendingWritesForTest();

                        ScrollPage page = qdrant.qdrantClient().scrollPoints(null, 50);
                        assertThat(page.points()).isEmpty();
                    } finally {
                        releaseEmbed.countDown();
                        indexService.shutdown();
                    }
                });
    }
}
