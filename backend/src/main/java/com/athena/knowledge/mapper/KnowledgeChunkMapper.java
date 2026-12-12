package com.athena.knowledge.mapper;

import com.athena.knowledge.entity.KnowledgeChunkEntity;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.typehandler.ChunkLocatorTypeHandler;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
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
    class ChunkProjection {
        private String id;
        private String documentId;
        private String versionId;
        private Integer ordinal;
        private String content;
        private ChunkLocator locator;
        private String title;
        private String knowledgeBaseId;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getDocumentId() {
            return documentId;
        }

        public void setDocumentId(String documentId) {
            this.documentId = documentId;
        }

        public String getVersionId() {
            return versionId;
        }

        public void setVersionId(String versionId) {
            this.versionId = versionId;
        }

        public Integer getOrdinal() {
            return ordinal;
        }

        public void setOrdinal(Integer ordinal) {
            this.ordinal = ordinal;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }

        public ChunkLocator getLocator() {
            return locator;
        }

        public void setLocator(ChunkLocator locator) {
            this.locator = locator;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String getKnowledgeBaseId() {
            return knowledgeBaseId;
        }

        public void setKnowledgeBaseId(String knowledgeBaseId) {
            this.knowledgeBaseId = knowledgeBaseId;
        }
    }

    @Insert("""
            INSERT INTO knowledge_chunks(id, document_id, version_id, ordinal, content, locator, token_count)
            VALUES(#{id}, #{documentId}, #{versionId}, #{ordinal}, #{content}, #{locator, typeHandler=com.athena.knowledge.typehandler.ChunkLocatorTypeHandler}, #{tokenCount})
            """)
    void insertChunk(@Param("id") String id, @Param("documentId") String documentId,
            @Param("versionId") String versionId, @Param("ordinal") int ordinal,
            @Param("content") String content, @Param("locator") ChunkLocator locator,
            @Param("tokenCount") int tokenCount);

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
    @Results(id = "chunkProjectionMap", value = {
        @Result(column = "id", property = "id"),
        @Result(column = "document_id", property = "documentId"),
        @Result(column = "version_id", property = "versionId"),
        @Result(column = "ordinal", property = "ordinal"),
        @Result(column = "content", property = "content"),
        @Result(column = "locator", property = "locator", typeHandler = ChunkLocatorTypeHandler.class),
        @Result(column = "title", property = "title"),
        @Result(column = "knowledge_base_id", property = "knowledgeBaseId")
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

    record VisibleVersion(String versionId, String embeddingProfileId) {}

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
}
