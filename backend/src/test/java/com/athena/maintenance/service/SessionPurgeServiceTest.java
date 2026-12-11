package com.athena.maintenance.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.athena.config.AthenaProperties;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.storage.ObjectStorageService;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SessionPurgeServiceTest {

    @Test
    void purgeSessionsByIds_deletesInTopologicalOrderAndCleansMinioKeys() {
        List<String> calls = new ArrayList<>();
        DatabaseMaintenanceMapper mapper =
                (DatabaseMaintenanceMapper)
                        Proxy.newProxyInstance(
                                DatabaseMaintenanceMapper.class.getClassLoader(),
                                new Class<?>[] {DatabaseMaintenanceMapper.class},
                                (proxy, method, args) -> {
                                    calls.add(method.getName());
                                    if ("findMinioObjectKeysForSessions".equals(method.getName())) {
                                        return List.of("uploads/a.pdf", "logs/skill.log");
                                    }
                                    if ("deleteSessionsByIds".equals(method.getName())) {
                                        @SuppressWarnings("unchecked")
                                        List<String> ids = (List<String>) args[0];
                                        return ids.size();
                                    }
                                    return 1;
                                });

        List<String> deletedKeys = new ArrayList<>();
        AthenaProperties props = new AthenaProperties();
        ObjectStorageService storage =
                new ObjectStorageService(props) {
                    @Override
                    public void delete(String objectKey) {
                        if ("uploads/a.pdf".equals(objectKey)) {
                            throw new RuntimeException("transient minio error");
                        }
                        deletedKeys.add(objectKey);
                    }
                };

        SessionPurgeService service = new SessionPurgeService(mapper, storage);
        int deleted = service.purgeSessionsByIds(List.of("sess_1", "sess_1", "sess_2"));

        assertThat(deleted).isEqualTo(2);
        assertThat(calls)
                .containsExactly(
                        "findMinioObjectKeysForSessions",
                        "deleteSkillExecutionsBySessionIds",
                        "deleteSessionFilesBySessionIds",
                        "deleteRunInputRequestsBySessionIds",
                        "deleteRunToolCallsBySessionIds",
                        "deleteRunEventsBySessionIds",
                        "deleteRunReasoningRoundsBySessionIds",
                        "clearParentSummaryLinksBySessionIds",
                        "deleteContextSummariesBySessionIds",
                        "clearRunSelfAndReportLinksBySessionIds",
                        "deleteExecutionMessagesBySessionIds",
                        "clearConversationReplyLinksBySessionIds",
                        "deleteConversationMessagesBySessionIds",
                        "deleteRunSnapshotsBySessionIds",
                        "deleteRunsBySessionIds",
                        "deleteRunRequestsBySessionIds",
                        "deleteSessionsByIds");
        // 单个 MinIO 对象删除失败不阻断后续对象清理
        assertThat(deletedKeys).containsExactly("logs/skill.log");
    }

    @Test
    void purgeSessionsByIds_ignoresEmptyInput() {
        List<String> calls = new ArrayList<>();
        DatabaseMaintenanceMapper mapper =
                (DatabaseMaintenanceMapper)
                        Proxy.newProxyInstance(
                                DatabaseMaintenanceMapper.class.getClassLoader(),
                                new Class<?>[] {DatabaseMaintenanceMapper.class},
                                (proxy, method, args) -> {
                                    calls.add(method.getName());
                                    return 0;
                                });
        SessionPurgeService service = new SessionPurgeService(mapper, mock(ObjectStorageService.class));
        assertThat(service.purgeSessionsByIds(List.of())).isZero();
        assertThat(calls).isEmpty();
    }
}
