package com.athena.knowledge.mapper;

import com.athena.knowledge.entity.KnowledgeChunkEntity;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.typehandler.ChunkLocatorTypeHandler;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/**
 * 知识库分片 Mapper（knowledge_chunks）：正文、来源定位及活动版本校验。
 */
@Mapper
public interface KnowledgeChunkMapper extends BaseMapper<KnowledgeChunkEntity> {

        /**
         * 检索与详情投影行（仅投影正文、来源定位与文档归属字段）。
         */
        record ChunkProjection(
                        String id,
                        String documentId,
                        String versionId,
                        Integer ordinal,
                        String content,
                        ChunkLocator locator,
                        String title,
                        String knowledgeBaseId) {
        }

        record ChunkInsertRow(
                        String id,
                        String documentId,
                        String versionId,
                        int ordinal,
                        String content,
                        ChunkLocator locator,
                        int tokenCount) {
        }

        default void insertChunksBatch(List<ChunkInsertRow> rows) {
                if (rows == null || rows.isEmpty()) {
                        return;
                }
                insertChunksBatchInternal(rows);
        }

        @Insert("""
                        <script>
                        INSERT INTO knowledge_chunks(id, document_id, version_id, ordinal, content, locator, token_count)
                        VALUES
                        <foreach collection="rows" item="row" separator=",">
                            (#{row.id}, #{row.documentId}, #{row.versionId}, #{row.ordinal}, #{row.content}, #{row.locator, typeHandler=com.athena.knowledge.typehandler.ChunkLocatorTypeHandler}, #{row.tokenCount})
                        </foreach>
                        </script>
                        """)
        void insertChunksBatchInternal(@Param("rows") List<ChunkInsertRow> rows);

        /**
         * 读取单个可见分片详情（按文档与知识库权限过滤）。
         */
        @Select("""
                        SELECT c.id, c.document_id, c.version_id, c.ordinal, c.content, c.locator,
                               d.title, d.knowledge_base_id
                        FROM knowledge_chunks c
                        JOIN knowledge_document_versions v ON v.id = c.version_id
                        JOIN knowledge_documents d ON d.id = v.document_id
                        JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
                        WHERE c.id = #{chunkId}
                          AND d.knowledge_base_id = #{baseId}
                          AND d.deleted_at IS NULL
                          AND kb.deleted_at IS NULL
                          AND (kb.visibility_scope <> 'personal' OR d.owner_id = #{ownerId})
                        """)
        @Results(id = "chunkProjectionMap", value = {})
        @ConstructorArgs({
                        @Arg(column = "id", javaType = String.class, id = true),
                        @Arg(column = "document_id", javaType = String.class),
                        @Arg(column = "version_id", javaType = String.class),
                        @Arg(column = "ordinal", javaType = Integer.class),
                        @Arg(column = "content", javaType = String.class),
                        @Arg(column = "locator", javaType = ChunkLocator.class, typeHandler = ChunkLocatorTypeHandler.class),
                        @Arg(column = "title", javaType = String.class),
                        @Arg(column = "knowledge_base_id", javaType = String.class)
        })
        ChunkProjection getVisibleChunk(
                        @Param("ownerId") String ownerId,
                        @Param("baseId") String baseId,
                        @Param("chunkId") String chunkId);

        @Select("""
                        <script>
                        SELECT v.id AS version_id, v.embedding_profile_id
                        FROM knowledge_document_versions v
                        JOIN knowledge_documents d ON d.active_version_id = v.id AND d.id = v.document_id
                        JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
                        WHERE d.knowledge_base_id IN
                        <foreach collection="baseIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                        AND d.deleted_at IS NULL AND kb.deleted_at IS NULL
                        AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
                        </script>
                        """)
        List<VisibleVersion> visibleVersions(@Param("ownerId") String ownerId, @Param("baseIds") List<String> baseIds);

        record VisibleVersion(String versionId, String embeddingProfileId) {
        }

        @Select("""
                        <script>
                        SELECT c.id, c.document_id, c.version_id, c.ordinal, c.content, c.locator,
                               d.title, d.knowledge_base_id
                        FROM knowledge_chunks c
                        JOIN knowledge_documents d ON d.id = c.document_id AND d.active_version_id = c.version_id
                        JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
                        WHERE c.id IN
                        <foreach collection="chunkIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                        AND d.knowledge_base_id IN
                        <foreach collection="baseIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                        AND d.deleted_at IS NULL AND kb.deleted_at IS NULL
                        AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
                        </script>
                        """)
        @ResultMap("chunkProjectionMap")
        List<ChunkProjection> activeChunks(@Param("ownerId") String ownerId,
                        @Param("baseIds") List<String> baseIds, @Param("chunkIds") List<String> chunkIds);

        @Select("""
                        SELECT c.id, c.document_id, c.version_id, c.ordinal, c.content, c.locator,
                               d.title, d.knowledge_base_id
                        FROM knowledge_chunks c JOIN knowledge_documents d ON d.id = c.document_id
                        WHERE c.version_id = #{versionId} ORDER BY c.ordinal
                        """)
        @ResultMap("chunkProjectionMap")
        List<ChunkProjection> versionChunks(@Param("versionId") String versionId);

        @Select("SELECT COUNT(*) FROM knowledge_chunks WHERE version_id = #{versionId}")
        long countByVersionId(@Param("versionId") String versionId);

        @Select("""
                        SELECT c.id, c.document_id, c.version_id, c.ordinal, c.content, c.locator,
                               d.title, d.knowledge_base_id
                        FROM knowledge_chunks c JOIN knowledge_documents d ON d.id = c.document_id
                        WHERE c.version_id = #{versionId}
                        ORDER BY c.ordinal ASC
                        LIMIT #{limit} OFFSET #{offset}
                        """)
        @ResultMap("chunkProjectionMap")
        List<ChunkProjection> listVersionChunksPage(
                        @Param("versionId") String versionId,
                        @Param("offset") int offset,
                        @Param("limit") int limit);
}
