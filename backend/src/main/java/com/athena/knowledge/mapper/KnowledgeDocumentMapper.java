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
            WHERE owner_id = #{ownerId} AND deleted_at IS NULL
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
    @Select("SELECT * FROM knowledge_documents WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    KnowledgeDocumentEntity lockActiveById(@Param("id") String id);

    /**
     * 知识库可见文档数聚合投影。
     */
    record BaseDocumentCount(String knowledgeBaseId, long documentCount) {
    }

    /**
     * 批量统计各知识库对当前用户可见且未删除的文档数量。
     */
    @Select("""
            <script>
            SELECT d.knowledge_base_id AS knowledge_base_id, COUNT(*) AS document_count
            FROM knowledge_documents d
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id IN
              <foreach collection="baseIds" item="baseId" open="(" separator="," close=")">
                #{baseId}
              </foreach>
              AND d.deleted_at IS NULL
              AND kb.deleted_at IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
            GROUP BY d.knowledge_base_id
            </script>
            """)
    List<BaseDocumentCount> countVisibleDocumentsByBaseIds(
            @Param("ownerId") String ownerId,
            @Param("baseIds") List<String> baseIds);

    /**
     * 按可见性规则分页查询知识库内未删除文档（个人库/私有语义防越权：非个人库允许协作可见，个人库仅 owner 可见）。
     */
    @Select("""
            <script>
            SELECT d.*
            FROM knowledge_documents d
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id = #{baseId}
              AND d.deleted_at IS NULL
              AND kb.deleted_at IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
              <if test="queryPattern != null">
                AND d.title ILIKE #{queryPattern} ESCAPE '\\'
              </if>
              <if test="statuses != null and !statuses.isEmpty()">
                AND (
                  SELECT v.status
                  FROM knowledge_document_versions v
                  WHERE v.document_id = d.id
                  ORDER BY v.created_at DESC, v.id DESC
                  LIMIT 1
                ) IN
                <foreach collection="statuses" item="status" open="(" separator="," close=")">
                  #{status}
                </foreach>
              </if>
            ORDER BY d.updated_at DESC, d.id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<KnowledgeDocumentEntity> listVisibleDocuments(
            @Param("ownerId") String ownerId,
            @Param("baseId") String baseId,
            @Param("queryPattern") String queryPattern,
            @Param("statuses") List<String> statuses,
            @Param("offset") int offset,
            @Param("limit") int limit);

    /**
     * 统计符合条件的可见未删除文档总数。
     */
    @Select("""
            <script>
            SELECT COUNT(*)
            FROM knowledge_documents d
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id = #{baseId}
              AND d.deleted_at IS NULL
              AND kb.deleted_at IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
              <if test="queryPattern != null">
                AND d.title ILIKE #{queryPattern} ESCAPE '\\'
              </if>
              <if test="statuses != null and !statuses.isEmpty()">
                AND (
                  SELECT v.status
                  FROM knowledge_document_versions v
                  WHERE v.document_id = d.id
                  ORDER BY v.created_at DESC, v.id DESC
                  LIMIT 1
                ) IN
                <foreach collection="statuses" item="status" open="(" separator="," close=")">
                  #{status}
                </foreach>
              </if>
            </script>
            """)
    long countVisibleDocuments(
            @Param("ownerId") String ownerId,
            @Param("baseId") String baseId,
            @Param("queryPattern") String queryPattern,
            @Param("statuses") List<String> statuses);

    /**
     * 查询单条可见文档。
     */
    @Select("""
            SELECT d.*
            FROM knowledge_documents d
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.id = #{documentId}
              AND d.knowledge_base_id = #{baseId}
              AND d.deleted_at IS NULL
              AND kb.deleted_at IS NULL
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
