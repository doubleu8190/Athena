package com.athena.project.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.project.entity.ProjectEntity;

@Mapper
public interface ProjectMapper extends BaseMapper<ProjectEntity> {

    /**
     * 锁定指定用户的项目行（含已软删除记录，保证删除幂等性）。
     */
    @Select("SELECT * FROM projects WHERE id = #{id} AND owner_id = #{ownerId} FOR UPDATE")
    ProjectEntity selectByIdAndOwnerForUpdate(
            @Param("id") String id, @Param("ownerId") String ownerId);

    /**
     * 在创建或更新会话绑定时以共享行锁确认项目未软删除。
     */
    @Select(
            "SELECT * FROM projects "
                    + "WHERE id = #{id} AND owner_id = #{ownerId} AND deleted_time IS NULL "
                    + "FOR SHARE")
    ProjectEntity selectActiveByIdAndOwnerForShare(
            @Param("id") String id, @Param("ownerId") String ownerId);

    /**
     * 软删除项目时清理其与知识库的绑定关系。
     */
    @Delete(
            "DELETE FROM project_knowledge_bases "
                    + "WHERE project_id = #{projectId} AND owner_id = #{ownerId}")
    int deleteProjectKnowledgeBindings(
            @Param("projectId") String projectId, @Param("ownerId") String ownerId);
}
