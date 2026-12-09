package com.athena.knowledge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;

/**
 * 知识库文档 Mapper（knowledge_documents）。
 */
@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentEntity> {

    /**
     * 统计用户当前未软删除的知识库文档总数（用于配额校验）。
     */
    @Select("""
            SELECT COUNT(*) FROM knowledge_documents
            WHERE owner_id = #{ownerId} AND deleted_time IS NULL
            """)
    long countActiveByOwnerId(@Param("ownerId") String ownerId);

    /**
     * 加行锁查询文档记录。
     */
    @Select("SELECT * FROM knowledge_documents WHERE id = #{id} FOR UPDATE")
    KnowledgeDocumentEntity lockById(@Param("id") String id);

    /**
     * 加行锁查询未删除文档记录。
     */
    @Select("SELECT * FROM knowledge_documents WHERE id = #{id} AND deleted_time IS NULL FOR UPDATE")
    KnowledgeDocumentEntity lockActiveById(@Param("id") String id);

    /**
     * 按可见性规则分页查询知识库内未删除文档（个人库/私有语义防越权：非个人库允许协作可见，个人库仅 owner 可见）。
     */
    @Select("""
            SELECT d.*
            FROM knowledge_documents d
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id = #{baseId}
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope <> 'personal' OR d.owner_id = #{ownerId})
            ORDER BY d.updated_at DESC, d.id DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<KnowledgeDocumentEntity> listVisibleDocuments(
            @Param("ownerId") String ownerId,
            @Param("baseId") String baseId,
            @Param("offset") int offset,
            @Param("limit") int limit);

    /**
     * 查询单条可见文档。
     */
    @Select("""
            SELECT d.*
            FROM knowledge_documents d
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.id = #{documentId}
              AND d.knowledge_base_id = #{baseId}
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope <> 'personal' OR d.owner_id = #{ownerId})
            """)
    KnowledgeDocumentEntity findVisibleDocument(
            @Param("ownerId") String ownerId,
            @Param("baseId") String baseId,
            @Param("documentId") String documentId);

    /**
     * 显式发布版本并清空 pending_version_id（避免 MyBatis-Plus updateById 忽略 null 字段）。
     */
    @Update("""
            UPDATE knowledge_documents
            SET active_version_id = #{activeVersionId},
                pending_version_id = NULL,
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND pending_version_id = #{expectedPendingVersionId}
            """)
    int publishVersion(
            @Param("id") String id,
            @Param("activeVersionId") String activeVersionId,
            @Param("expectedPendingVersionId") String expectedPendingVersionId,
            @Param("updatedAt") Instant updatedAt);

    /**
     * 显式清空 pending_version_id。
     */
    @Update("""
            UPDATE knowledge_documents
            SET pending_version_id = NULL,
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND pending_version_id = #{expectedPendingVersionId}
            """)
    int clearPendingVersion(
            @Param("id") String id,
            @Param("expectedPendingVersionId") String expectedPendingVersionId,
            @Param("updatedAt") Instant updatedAt);
}
