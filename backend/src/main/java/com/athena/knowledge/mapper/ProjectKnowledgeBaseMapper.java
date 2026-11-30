package com.athena.knowledge.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.knowledge.entity.KnowledgeBaseEntity;

/**
 * 项目与知识库绑定关系 Mapper（project_knowledge_bases）。
 */
@Mapper
public interface ProjectKnowledgeBaseMapper {

    /**
     * 查询项目已绑定的未软删除知识库列表（按绑定时间倒序）。
     */
    @Select("""
            SELECT kb.*
            FROM project_knowledge_bases pkb
            JOIN knowledge_bases kb ON kb.id = pkb.knowledge_base_id
            WHERE pkb.project_id = #{projectId}
              AND pkb.owner_id = #{ownerId}
              AND kb.deleted_time IS NULL
            ORDER BY pkb.created_at DESC, kb.id DESC
            """)
    List<KnowledgeBaseEntity> listProjectBases(
            @Param("ownerId") String ownerId, @Param("projectId") String projectId);

    /**
     * 统计项目当前绑定的活跃知识库数量。
     */
    @Select("""
            SELECT COUNT(*)
            FROM project_knowledge_bases pkb
            JOIN knowledge_bases kb ON kb.id = pkb.knowledge_base_id
            WHERE pkb.project_id = #{projectId}
              AND pkb.owner_id = #{ownerId}
              AND kb.deleted_time IS NULL
            """)
    long countProjectBases(@Param("ownerId") String ownerId, @Param("projectId") String projectId);

    /**
     * 检查项目是否已绑定指定知识库。
     */
    @Select("""
            SELECT COUNT(*)
            FROM project_knowledge_bases
            WHERE project_id = #{projectId}
              AND knowledge_base_id = #{baseId}
            """)
    long existsBinding(@Param("projectId") String projectId, @Param("baseId") String baseId);

    /**
     * 幂等写入项目与知识库绑定关系。
     */
    @Insert("""
            INSERT INTO project_knowledge_bases (project_id, knowledge_base_id, owner_id, created_at)
            VALUES (#{projectId}, #{baseId}, #{ownerId}, #{createdAt})
            ON CONFLICT (project_id, knowledge_base_id) DO NOTHING
            """)
    int insertBinding(
            @Param("projectId") String projectId,
            @Param("baseId") String baseId,
            @Param("ownerId") String ownerId,
            @Param("createdAt") Instant createdAt);

    /**
     * 解除项目与指定知识库的绑定关系。
     */
    @Delete("""
            DELETE FROM project_knowledge_bases
            WHERE project_id = #{projectId}
              AND knowledge_base_id = #{baseId}
              AND owner_id = #{ownerId}
            """)
    int deleteBinding(
            @Param("ownerId") String ownerId,
            @Param("projectId") String projectId,
            @Param("baseId") String baseId);
}
