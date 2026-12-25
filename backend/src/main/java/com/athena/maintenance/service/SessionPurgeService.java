package com.athena.maintenance.service;

import com.athena.common.CommonUtils;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper.SessionDeleteTarget;
import com.athena.storage.ObjectStorageService;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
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
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SKILL_EXECUTIONS, ids);
        maintenanceMapper.deleteBySessionIds(SessionDeleteTarget.SESSION_FILES, ids);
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
