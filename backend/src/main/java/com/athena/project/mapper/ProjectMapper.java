package com.athena.project.mapper;

import com.athena.project.entity.ProjectEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ProjectMapper extends BaseMapper<ProjectEntity> {

        /**
         * 锁定指定用户的项目行（含已软删除记录，保证删除幂等性）。
         */
        @Select("SELECT * FROM projects WHERE id = #{id} AND owner_id = #{ownerId} FOR UPDATE")
        @ResultMap("mybatis-plus_ProjectEntity")
        ProjectEntity selectByIdAndOwnerForUpdate(
                        @Param("id") String id, @Param("ownerId") String ownerId);

        /**
         * 显式更新项目字段并绑定 JSONB TypeHandler，避免 UpdateWrapper 丢失集合类型映射。
         */
        @Update("UPDATE projects "
                        + "SET name = #{name}, "
                        + "description = #{description}, "
                        + "instructions = #{instructions}, "
                        + "default_skill_ids = #{defaultSkillIds, typeHandler=com.athena.config.typehandler.StringListJsonbTypeHandler}, "
                        + "updated_at = #{updatedAt} "
                        + "WHERE id = #{id} AND owner_id = #{ownerId} AND deleted_at IS NULL")
        int updateProjectFields(ProjectEntity entity);

        /**
         * 软删除项目时清理其与知识库的绑定关系。
         */
        @Delete("DELETE FROM project_knowledge_bases "
                        + "WHERE project_id = #{projectId} AND owner_id = #{ownerId}")
        int deleteProjectKnowledgeBindings(
                        @Param("projectId") String projectId, @Param("ownerId") String ownerId);
}
