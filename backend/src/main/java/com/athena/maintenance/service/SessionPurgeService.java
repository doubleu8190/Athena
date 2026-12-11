package com.athena.maintenance.service;

import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.storage.ObjectStorageService;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 按拓扑外键顺序物理清理会话及其全量子表，并在事务提交后最佳努力清理关联 MinIO 对象。
 */
@Service
public class SessionPurgeService {

    private static final Logger log = LoggerFactory.getLogger(SessionPurgeService.class);

    private final DatabaseMaintenanceMapper maintenanceMapper;
    private final ObjectStorageService objectStorageService;

    @Autowired
    public SessionPurgeService(
            DatabaseMaintenanceMapper maintenanceMapper,
            Optional<ObjectStorageService> objectStorageService) {
        this(
                maintenanceMapper,
                objectStorageService != null ? objectStorageService.orElse(null) : null);
    }

    SessionPurgeService(
            DatabaseMaintenanceMapper maintenanceMapper, ObjectStorageService objectStorageService) {
        this.maintenanceMapper = maintenanceMapper;
        this.objectStorageService = objectStorageService;
    }

    /**
     * 在单事务内按外键依赖拓扑顺序物理删除指定会话及其所有关联记录。
     */
    @Transactional(rollbackFor = Exception.class)
    public int purgeSessionsByIds(List<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return 0;
        }
        List<String> ids =
                sessionIds.stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .distinct()
                        .toList();
        if (ids.isEmpty()) {
            return 0;
        }

        List<String> minioKeys =
                objectStorageService != null
                        ? maintenanceMapper.findMinioObjectKeysForSessions(ids)
                        : List.of();

        // 1. 先删除强引用 run_tool_calls 的叶子表（ON DELETE RESTRICT）
        maintenanceMapper.deleteSkillExecutionsBySessionIds(ids);
        maintenanceMapper.deleteSessionFilesBySessionIds(ids);
        // 2. 删除强引用 conversation_messages 的中断表，以及强引用 execution_messages 的工具调用表
        maintenanceMapper.deleteRunInputRequestsBySessionIds(ids);
        maintenanceMapper.deleteRunToolCallsBySessionIds(ids);
        // 3. 删除其余 run 子表与自引用摘要链
        maintenanceMapper.deleteRunEventsBySessionIds(ids);
        maintenanceMapper.deleteRunReasoningRoundsBySessionIds(ids);
        maintenanceMapper.clearParentSummaryLinksBySessionIds(ids);
        maintenanceMapper.deleteContextSummariesBySessionIds(ids);
        // 4. 解除 runs 与 conversation_messages 的循环/自引用外键后删除消息与 runs
        maintenanceMapper.clearRunSelfAndReportLinksBySessionIds(ids);
        maintenanceMapper.deleteExecutionMessagesBySessionIds(ids);
        maintenanceMapper.clearConversationReplyLinksBySessionIds(ids);
        maintenanceMapper.deleteConversationMessagesBySessionIds(ids);
        maintenanceMapper.deleteRunSnapshotsBySessionIds(ids);
        maintenanceMapper.deleteRunsBySessionIds(ids);
        maintenanceMapper.deleteRunRequestsBySessionIds(ids);
        int deleted = maintenanceMapper.deleteSessionsByIds(ids);

        scheduleMinioCleanup(minioKeys);
        return deleted;
    }

    private void scheduleMinioCleanup(List<String> minioKeys) {
        if (objectStorageService == null || minioKeys == null || minioKeys.isEmpty()) {
            return;
        }
        Runnable cleanupTask = () -> deleteMinioObjectsBestEffort(minioKeys);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            cleanupTask.run();
                        }
                    });
        } else {
            cleanupTask.run();
        }
    }

    private void deleteMinioObjectsBestEffort(List<String> minioKeys) {
        for (String key : minioKeys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            try {
                objectStorageService.delete(key);
            } catch (Exception e) {
                log.warn("清理会话关联 MinIO 对象失败: key={}, err={}", key, e.getMessage());
            }
        }
    }
}
