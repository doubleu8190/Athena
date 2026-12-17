package com.athena.memory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.memory.MemoryIntegrationTestSupport;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
                        assertThat(indexService.getTrackedMemoryEpochCount()).isZero();
                        assertThat(indexService.getMemoryEpoch("umem_race")).isZero();
                    } finally {
                        releaseEmbed.countDown();
                        indexService.shutdown();
                    }
                });
    }

    @Test
    void memoryEpochsAreReleasedAfterIndexAndProjectDelete() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedQdrant(
                "mem_idx_epoch_gc",
                DIMENSIONS,
                qdrant -> {
                    MemoryIndexService indexService =
                            MemoryIntegrationTestSupport.createIndexService(qdrant, DIMENSIONS, null);
                    try {
                        for (int i = 0; i < 20; i++) {
                            UserMemoryEntity entity = new UserMemoryEntity();
                            entity.setId("umem_gc_" + i);
                            entity.setUserId("u1");
                            entity.setScope(MemoryScope.PROJECT);
                            entity.setProjectId("proj_1");
                            entity.setCategory(MemoryCategory.FACT);
                            entity.setPinned(false);
                            entity.setContent("记忆内容 " + i);
                            entity.setSource(UserMemorySource.MANUAL);
                            entity.setCreatedAt(Instant.now());
                            entity.setUpdatedAt(Instant.now());
                            indexService.indexMemoryAsync(entity);
                        }
                        indexService.awaitPendingWritesForTest();
                        assertThat(indexService.getTrackedMemoryEpochCount()).isZero();

                        // 同一条记忆连续更新与项目级删除后，仍应彻底回收 epoch 条目
                        UserMemoryEntity repeated = new UserMemoryEntity();
                        repeated.setId("umem_gc_repeat");
                        repeated.setUserId("u1");
                        repeated.setScope(MemoryScope.PROJECT);
                        repeated.setProjectId("proj_1");
                        repeated.setCategory(MemoryCategory.FACT);
                        repeated.setPinned(false);
                        repeated.setContent("首次内容");
                        repeated.setSource(UserMemorySource.MANUAL);
                        repeated.setCreatedAt(Instant.now());
                        repeated.setUpdatedAt(Instant.now());
                        indexService.indexMemoryAsync(repeated);
                        repeated.setContent("二次更新");
                        indexService.indexMemoryAsync(repeated);
                        indexService.deleteProjectMemoriesAsync("u1", "proj_1");
                        indexService.awaitPendingWritesForTest();

                        assertThat(indexService.getTrackedMemoryEpochCount()).isZero();
                        assertThat(indexService.getMemoryEpoch("umem_gc_repeat")).isZero();
                    } finally {
                        indexService.shutdown();
                    }
                });
    }

    @Test
    void monotonicEpochPreventsAbaOverwriteAndReleasesOnRejectedExecution() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedQdrant(
                "mem_idx_aba",
                DIMENSIONS,
                qdrant -> {
                    AtomicBoolean blockEmbed = new AtomicBoolean(false);
                    CountDownLatch embedEntered = new CountDownLatch(1);
                    CountDownLatch releaseEmbed = new CountDownLatch(1);
                    MemoryIndexService indexService =
                            MemoryIntegrationTestSupport.createIndexService(
                                    qdrant,
                                    DIMENSIONS,
                                    () -> {
                                        if (blockEmbed.get()) {
                                            embedEntered.countDown();
                                            try {
                                                releaseEmbed.await(5, TimeUnit.SECONDS);
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                            }
                                        }
                                    });
                    try {
                        UserMemoryEntity first = new UserMemoryEntity();
                        first.setId("umem_aba");
                        first.setUserId("u1");
                        first.setScope(MemoryScope.PERSONAL);
                        first.setCategory(MemoryCategory.FACT);
                        first.setPinned(false);
                        first.setContent("旧内容");
                        first.setSource(UserMemorySource.MANUAL);
                        first.setCreatedAt(Instant.now());
                        first.setUpdatedAt(Instant.now());

                        // 第一次索引完成并回收 epoch（假设期间外部拿到过 firstEpoch=1）
                        indexService.indexMemoryAsync(first);
                        long firstEpoch = indexService.getMemoryEpoch("umem_aba");
                        assertThat(firstEpoch).isEqualTo(1L);
                        indexService.awaitPendingWritesForTest();
                        assertThat(indexService.getTrackedMemoryEpochCount()).isZero();

                        // 再次索引同一 memoryId 时阻塞嵌入，确保 latest 确定处于 in-flight 状态，验证滞后任务无法以 firstEpoch 覆盖新数据或误删新 epoch
                        blockEmbed.set(true);
                        UserMemoryEntity latest = new UserMemoryEntity();
                        latest.setId("umem_aba");
                        latest.setUserId("u1");
                        latest.setScope(MemoryScope.PERSONAL);
                        latest.setCategory(MemoryCategory.FACT);
                        latest.setPinned(false);
                        latest.setContent("新内容");
                        latest.setSource(UserMemorySource.MANUAL);
                        latest.setCreatedAt(Instant.now());
                        latest.setUpdatedAt(Instant.now());

                        indexService.indexMemoryAsync(latest);
                        assertThat(embedEntered.await(5, TimeUnit.SECONDS)).isTrue();
                        long secondEpoch = indexService.getMemoryEpoch("umem_aba");
                        assertThat(secondEpoch).isGreaterThan(firstEpoch);

                        indexService.indexMemorySync(first, firstEpoch, 0L);
                        assertThat(indexService.getMemoryEpoch("umem_aba")).isEqualTo(secondEpoch);

                        releaseEmbed.countDown();
                        indexService.awaitPendingWritesForTest();
                        assertThat(indexService.getTrackedMemoryEpochCount()).isZero();

                        ScrollPage page = qdrant.qdrantClient().scrollPoints(null, 50);
                        assertThat(page.points()).hasSize(1);
                        assertThat(page.points().get(0).memoryId()).isEqualTo("umem_aba");

                        // 线程池关闭后提交任务被拒绝时，必须同步清理已分配的 epoch
                        indexService.shutdown();
                        assertThatThrownBy(() -> indexService.indexMemoryAsync(latest))
                                .isInstanceOf(RejectedExecutionException.class);
                        assertThatThrownBy(() -> indexService.deleteMemoryAsync("umem_aba"))
                                .isInstanceOf(RejectedExecutionException.class);
                        assertThat(indexService.getTrackedMemoryEpochCount()).isZero();
                    } finally {
                        releaseEmbed.countDown();
                        indexService.shutdown();
                    }
                });
    }
}
