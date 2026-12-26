package com.athena.memory.service;

import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.memory.client.MemoryQdrantClient.ScrolledMemoryPoint;
import com.athena.memory.service.MemoryIndexService.ReconcileResult;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MemoryIndexReconciler {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexReconciler.class);

    private final MemoryQdrantClient qdrantClient;

    MemoryIndexReconciler(MemoryQdrantClient qdrantClient) {
        this.qdrantClient = qdrantClient;
    }

    ReconcileResult reconcile(UserMemoryMapper memoryMapper, int pageSize, int maxPages) {
        int scanned = 0;
        int deletedOrphans = 0;
        String offset = null;
        for (int page = 0; page < maxPages; page++) {
            ScrollPage scrollPage = qdrantClient.scrollPoints(offset, pageSize);
            List<ScrolledMemoryPoint> points = scrollPage.points();
            if (points == null || points.isEmpty()) {
                break;
            }
            scanned += points.size();
            deletedOrphans += deletePageOrphans(memoryMapper, points);
            offset = scrollPage.nextOffset();
            if (offset == null || offset.isBlank()) {
                break;
            }
        }
        if (deletedOrphans > 0) {
            log.info("memory_qdrant_reconciled scanned={} deleted_orphans={}", scanned, deletedOrphans);
        }
        return new ReconcileResult(scanned, deletedOrphans);
    }

    private int deletePageOrphans(UserMemoryMapper memoryMapper, List<ScrolledMemoryPoint> points) {
        Set<String> existingIds = loadExistingMemoryIds(memoryMapper, points);
        List<String> orphanPointIds = collectOrphanPointIds(points, existingIds);
        if (orphanPointIds.isEmpty()) {
            return 0;
        }
        qdrantClient.deleteByPointIds(orphanPointIds);
        return orphanPointIds.size();
    }

    @SuppressWarnings("null")
    private static Set<String> loadExistingMemoryIds(
            UserMemoryMapper memoryMapper, List<ScrolledMemoryPoint> points) {
        List<String> memoryIds = points.stream()
                .map(ScrolledMemoryPoint::memoryId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (memoryIds.isEmpty()) {
            return Set.of();
        }
        List<UserMemoryEntity> existing = memoryMapper.selectList(
                new QueryWrapper<UserMemoryEntity>()
                        .select("id")
                        .in("id", memoryIds)
                        .isNull("eval_trial_id"));
        Set<String> existingIds = new HashSet<>();
        if (existing != null) {
            for (UserMemoryEntity row : existing) {
                if (row != null && row.getId() != null) {
                    existingIds.add(row.getId());
                }
            }
        }
        return existingIds;
    }

    private static List<String> collectOrphanPointIds(
            List<ScrolledMemoryPoint> points, Set<String> existingIds) {
        List<String> orphanPointIds = new ArrayList<>();
        for (ScrolledMemoryPoint point : points) {
            if (point.memoryId() == null
                    || point.memoryId().isBlank()
                    || !existingIds.contains(point.memoryId())) {
                orphanPointIds.add(point.pointId());
            }
        }
        return orphanPointIds;
    }
}
