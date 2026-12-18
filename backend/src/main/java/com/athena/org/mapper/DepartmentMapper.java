package com.athena.org.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import com.athena.org.entity.DepartmentEntity;

@Mapper
public interface DepartmentMapper extends BaseMapper<DepartmentEntity> {

    default void upsertBatch(List<DepartmentEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        upsertBatchInternal(rows);
    }

    @Insert({
            "<script>",
            "INSERT INTO departments (id, external_id, parent_id, name, path, sort_order,",
            "status, last_synced_at, created_at, updated_at) VALUES",
            "<foreach collection='rows' item='row' separator=','>",
            "(#{row.id}, #{row.externalId}, #{row.parentId}, #{row.name}, #{row.path},",
            "#{row.sortOrder}, #{row.status}, #{row.lastSyncedAt}, #{row.createdAt},",
            "#{row.updatedAt})",
            "</foreach>",
            "ON CONFLICT (external_id) DO UPDATE SET",
            "parent_id = EXCLUDED.parent_id,",
            "name = EXCLUDED.name,",
            "path = EXCLUDED.path,",
            "sort_order = EXCLUDED.sort_order,",
            "status = EXCLUDED.status,",
            "last_synced_at = EXCLUDED.last_synced_at,",
            "updated_at = EXCLUDED.updated_at",
            "</script>"
    })
    void upsertBatchInternal(@Param("rows") List<DepartmentEntity> rows);

    @org.apache.ibatis.annotations.Select("SELECT pg_try_advisory_xact_lock(#{lockKey})")
    Boolean tryAcquireAdvisoryXactLock(@Param("lockKey") long lockKey);
}
