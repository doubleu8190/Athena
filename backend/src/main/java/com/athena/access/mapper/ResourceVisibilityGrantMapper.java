package com.athena.access.mapper;

import com.athena.access.entity.ResourceVisibilityGrantEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ResourceVisibilityGrantMapper extends BaseMapper<ResourceVisibilityGrantEntity> {

    default void insertBatch(List<ResourceVisibilityGrantEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        insertBatchInternal(rows);
    }

    @Insert({
            "<script>",
            "INSERT INTO resource_visibility_grants (",
            "id, resource_type, resource_id, target_type, target_id, include_subdepartments, created_at",
            ") VALUES ",
            "<foreach collection='rows' item='row' separator=','>",
            "(#{row.id}, #{row.resourceType}, #{row.resourceId}, #{row.targetType}, #{row.targetId}, ",
            "#{row.includeSubdepartments}, #{row.createdAt})",
            "</foreach>",
            "</script>"
    })
    void insertBatchInternal(@Param("rows") List<ResourceVisibilityGrantEntity> rows);
}
