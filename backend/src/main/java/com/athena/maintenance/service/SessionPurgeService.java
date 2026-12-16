package com.athena.maintenance.service;

import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper.RunChildDeleteTarget;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper.SessionDeleteTarget;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper.SessionLinkClearTarget;
import com.athena.storage.ObjectStorageService;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import com.athena.common.CommonUtils;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionPurgeService {

    private static final Logger log = LoggerFactory.getLogger(SessionPurgeService.class);

    private final DatabaseMaintenanceMapper maintenanceMapper;
    private final ObjectStorageService objectStorageService;

    public SessionPurgeService(
            DatabaseMaintenanceMapper maintenanceMapper, ObjectStorageService objectStorageService) {
        this.maintenanceMapper = maintenanceMapper;
        this.objectStorageService = objectStorageService;
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public int purgeSessionsByIds(List<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return 0;
        }
        List<String> ids = sessionIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return 0;
        }

        List<String> minioKeys = maintenanceMapper.findMinioObjectKeysForSessions(ids);

        // 1. 先删除强引用 run_tool_calls 的叶子表（ON DELETE RESTRICT）
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SKILL_EXECUTIONS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SESSION_FILES, ids);
        // 2. 删除强引用 conversation_messages 的中断表，以及强引用 execution_messages 的工具调用表
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.RUN_INPUT_REQUESTS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.RUN_TOOL_CALLS, ids);
        // 3. 删除其余 run 子表与自引用压缩账本/分块链
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.RUN_EVENTS, ids);
        maintenanceMapper.deleteRunChildBySessionIds(RunChildDeleteTarget.RUN_REASONING_ROUNDS, ids);
        maintenanceMapper.clearLinksBySessionIds(SessionLinkClearTarget.PARENT_LEDGER_LINKS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SESSION_CONTEXT_LEDGERS, ids);
        maintenanceMapper.clearLinksBySessionIds(SessionLinkClearTarget.FOLDED_EPISODE_LINKS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SESSION_CONTEXT_EPISODES, ids);
        // 4. 解除 runs 与 conversation_messages 的循环/自引用外键后删除消息与 runs
        maintenanceMapper.clearLinksBySessionIds(SessionLinkClearTarget.RUN_SELF_AND_REPORT_LINKS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.EXECUTION_MESSAGES, ids);
        maintenanceMapper.clearLinksBySessionIds(SessionLinkClearTarget.CONVERSATION_REPLY_LINKS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.CONVERSATION_MESSAGES, ids);
        maintenanceMapper.deleteRunChildBySessionIds(RunChildDeleteTarget.RUN_SNAPSHOTS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.RUNS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.RUN_REQUESTS, ids);
        int deleted = maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SESSIONS, ids);

        scheduleMinioCleanup(minioKeys);
        return deleted;
    }

    private void scheduleMinioCleanup(List<String> minioKeys) {
        if (minioKeys == null || minioKeys.isEmpty()) {
            return;
        }
        CommonUtils.runAfterCommit(() -> deleteMinioObjectsBestEffort(minioKeys));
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
