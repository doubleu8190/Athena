package com.athena.maintenance.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.athena.config.AthenaProperties.MaintenanceWorkerProperties;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.maintenance.service.SessionPurgeService;
import com.athena.memory.service.MemoryIndexService;
import com.athena.preference.mapper.UserMemoryMapper;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DatabaseMaintenanceSchedulerTest {

    @Test
    void runMaintenanceCycle_executesAllPhasesAndIsolatesFailures() {
        List<String> mapperCalls = new ArrayList<>();
        DatabaseMaintenanceMapper mapper =
                (DatabaseMaintenanceMapper)
                        Proxy.newProxyInstance(
                                DatabaseMaintenanceMapper.class.getClassLoader(),
                                new Class<?>[] {DatabaseMaintenanceMapper.class},
                                (proxy, method, args) -> {
                                    mapperCalls.add(method.getName());
                                    return switch (method.getName()) {
                                        case "deleteExpiredAuthSessions" ->
                                                throw new RuntimeException("simulated auth error");
                                        case "deleteExpiredRunRequests" -> 2;
                                        case "deleteExpiredKnowledgeRequests" -> 1;
                                        case "selectExpiredSoftDeletedSessionIds" ->
                                                List.of("sess_old_1");
                                        case "selectOrphanedEvalSessionIds" ->
                                                List.of("sess_eval_orphan_1");
                                        default -> 0;
                                    };
                                });

        List<List<String>> purgedBatches = new ArrayList<>();
        SessionPurgeService purgeService =
                new SessionPurgeService(mapper, mock(com.athena.storage.ObjectStorageService.class)) {
                    @Override
                    public int purgeSessionsByIds(List<String> sessionIds) {
                        purgedBatches.add(sessionIds);
                        return sessionIds.size();
                    }
                };

        List<Boolean> reconcileInvoked = new ArrayList<>();
        MemoryIndexService memoryIndexService =
                new MemoryIndexService(
                        mock(com.athena.memory.client.MemoryQdrantClient.class),
                        mock(com.athena.knowledge.client.RemoteEmbeddingClient.class),
                        new com.athena.knowledge.pipeline.ChineseTokenizer()) {
                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public ReconcileResult reconcileOrphanVectors(
                            UserMemoryMapper memoryMapper, int pageSize, int maxPages) {
                        reconcileInvoked.add(true);
                        return new ReconcileResult(5, 2);
                    }
                };

        UserMemoryMapper memoryMapper =
                (UserMemoryMapper)
                        Proxy.newProxyInstance(
                                UserMemoryMapper.class.getClassLoader(),
                                new Class<?>[] {UserMemoryMapper.class},
                                (proxy, method, args) -> null);

        MaintenanceWorkerProperties config = new MaintenanceWorkerProperties();
        config.setBatchSize(50);
        Clock clock = Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC);

        DatabaseMaintenanceScheduler scheduler =
                new DatabaseMaintenanceScheduler(
                        mapper, purgeService, memoryIndexService, memoryMapper, config, clock);

        scheduler.runMaintenanceCycle();

        // auth_sessions 阶段失败后，后续阶段仍然正常执行
        assertThat(mapperCalls)
                .contains(
                        "deleteExpiredAuthSessions",
                        "deleteExpiredRunRequests",
                        "deleteExpiredKnowledgeRequests",
                        "selectExpiredSoftDeletedSessionIds",
                        "selectOrphanedEvalSessionIds");
        assertThat(purgedBatches)
                .containsExactly(List.of("sess_old_1"), List.of("sess_eval_orphan_1"));
        assertThat(reconcileInvoked).containsExactly(true);
    }
}
