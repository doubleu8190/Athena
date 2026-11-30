package com.athena.knowledge.mapper;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.knowledge.entity.KnowledgeChunkEntity;

/**
 * 知识库分片 Mapper（knowledge_chunks）：支持 pgvector HNSW 余弦检索与 GIN tsvector 全文检索。
 */
@Mapper
public interface KnowledgeChunkMapper extends BaseMapper<KnowledgeChunkEntity> {

    /**
     * 检索与详情投影行（跳过 1024 维 embedding 与 tsvector 大列，减少传输与反序列化开销）。
     */
    class ChunkProjection {
        private String id;
        private String documentId;
        private String versionId;
        private Integer ordinal;
        private String content;
        private Map<String, Object> locator;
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

        public Map<String, Object> getLocator() {
            return locator;
        }

        public void setLocator(Map<String, Object> locator) {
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

    /**
     * 写入分片（含 PostgreSQL to_tsvector('simple', ...) 与 pgvector 向量转换）。
     */
    @Insert("""
            INSERT INTO knowledge_chunks (
                id, document_id, version_id, ordinal, content, locator, token_count, search_document, embedding
            ) VALUES (
                #{id}, #{documentId}, #{versionId}, #{ordinal}, #{content},
                CAST(#{locatorJson} AS jsonb), #{tokenCount},
                to_tsvector('simple', #{searchText}),
                CAST(#{embeddingLiteral} AS vector)
            )
            """)
    void insertChunk(
            @Param("id") String id,
            @Param("documentId") String documentId,
            @Param("versionId") String versionId,
            @Param("ordinal") int ordinal,
            @Param("content") String content,
            @Param("locatorJson") String locatorJson,
            @Param("tokenCount") int tokenCount,
            @Param("searchText") String searchText,
            @Param("embeddingLiteral") String embeddingLiteral);

    /**
     * 删除指定版本的旧分片（用于重试/重新发布前清理）。
     */
    @Delete("DELETE FROM knowledge_chunks WHERE version_id = #{versionId}")
    int deleteByVersionId(@Param("versionId") String versionId);

    /**
     * 读取单个可见分片详情（跳过 embedding 与 search_document 大列）。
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
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope <> 'personal' OR d.owner_id = #{ownerId})
            """)
    @Results(id = "chunkProjectionMap", value = {
        @Result(column = "id", property = "id"),
        @Result(column = "document_id", property = "documentId"),
        @Result(column = "version_id", property = "versionId"),
        @Result(column = "ordinal", property = "ordinal"),
        @Result(column = "content", property = "content"),
        @Result(column = "locator", property = "locator", typeHandler = JsonbMapTypeHandler.class),
        @Result(column = "title", property = "title"),
        @Result(column = "knowledge_base_id", property = "knowledgeBaseId")
    })
    ChunkProjection getVisibleChunk(
            @Param("ownerId") String ownerId,
            @Param("baseId") String baseId,
            @Param("chunkId") String chunkId);

    /**
     * 基于 GIN tsvector 执行全文关键词检索（仅检索文档 active_version_id 对应的活跃分片）。
     */
    @Select("""
            <script>
            SELECT c.id, c.document_id, c.version_id, c.ordinal, c.content, c.locator,
                   d.title, d.knowledge_base_id
            FROM knowledge_chunks c
            JOIN knowledge_document_versions v ON v.id = c.version_id
            JOIN knowledge_documents d ON d.id = v.document_id AND d.active_version_id = v.id
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id IN
            <foreach collection="baseIds" item="bid" open="(" separator="," close=")">
                #{bid}
            </foreach>
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
              AND c.search_document @@ to_tsquery('simple', #{tsQuery})
            ORDER BY ts_rank_cd(c.search_document, to_tsquery('simple', #{tsQuery})) DESC
            LIMIT #{limit}
            </script>
            """)
    @Results(id = "keywordChunkProjectionMap", value = {
        @Result(column = "id", property = "id"),
        @Result(column = "document_id", property = "documentId"),
        @Result(column = "version_id", property = "versionId"),
        @Result(column = "ordinal", property = "ordinal"),
        @Result(column = "content", property = "content"),
        @Result(column = "locator", property = "locator", typeHandler = JsonbMapTypeHandler.class),
        @Result(column = "title", property = "title"),
        @Result(column = "knowledge_base_id", property = "knowledgeBaseId")
    })
    List<ChunkProjection> searchKeyword(
            @Param("ownerId") String ownerId,
            @Param("baseIds") List<String> baseIds,
            @Param("tsQuery") String tsQuery,
            @Param("limit") int limit);

    /**
     * 在事务局部开启 pgvector HNSW 迭代扫描，防止权限过滤导致近邻召回不足。
     */
    @Update("SET LOCAL hnsw.iterative_scan = relaxed_order")
    void enableHnswIterativeScan();

    /**
     * 基于 pgvector &lt;=&gt; 余弦距离执行语义检索（余弦相似度 = 1 - cosine_distance &gt;= minScore）。
     */
    @Select("""
            <script>
            SELECT c.id, c.document_id, c.version_id, c.ordinal, c.content, c.locator,
                   d.title, d.knowledge_base_id
            FROM knowledge_chunks c
            JOIN knowledge_document_versions v ON v.id = c.version_id
            JOIN knowledge_documents d ON d.id = v.document_id AND d.active_version_id = v.id
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id IN
            <foreach collection="baseIds" item="bid" open="(" separator="," close=")">
                #{bid}
            </foreach>
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
              AND c.embedding IS NOT NULL
              <if test="profileId != null">
                AND v.profile_id = #{profileId}
              </if>
              <if test="maxDistance != null">
                AND (c.embedding &lt;=&gt; CAST(#{vectorLiteral} AS vector)) &lt;= #{maxDistance}
              </if>
            ORDER BY (c.embedding &lt;=&gt; CAST(#{vectorLiteral} AS vector)) ASC
            LIMIT #{limit}
            </script>
            """)
    @Results(id = "semanticChunkProjectionMap", value = {
        @Result(column = "id", property = "id"),
        @Result(column = "document_id", property = "documentId"),
        @Result(column = "version_id", property = "versionId"),
        @Result(column = "ordinal", property = "ordinal"),
        @Result(column = "content", property = "content"),
        @Result(column = "locator", property = "locator", typeHandler = JsonbMapTypeHandler.class),
        @Result(column = "title", property = "title"),
        @Result(column = "knowledge_base_id", property = "knowledgeBaseId")
    })
    List<ChunkProjection> searchSemantic(
            @Param("ownerId") String ownerId,
            @Param("baseIds") List<String> baseIds,
            @Param("vectorLiteral") String vectorLiteral,
            @Param("limit") int limit,
            @Param("profileId") String profileId,
            @Param("maxDistance") Double maxDistance);

    /**
     * 探测目标知识库是否存在使用不同 embedding profile 的活跃分片。
     */
    @Select("""
            <script>
            SELECT 1
            FROM knowledge_chunks c
            JOIN knowledge_document_versions v ON v.id = c.version_id
            JOIN knowledge_documents d ON d.id = v.document_id AND d.active_version_id = v.id
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE d.knowledge_base_id IN
            <foreach collection="baseIds" item="bid" open="(" separator="," close=")">
                #{bid}
            </foreach>
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
              AND c.embedding IS NOT NULL
              AND v.profile_id &lt;&gt; #{profileId}
            LIMIT 1
            </script>
            """)
    Integer hasIncompatibleProfile(
            @Param("ownerId") String ownerId,
            @Param("baseIds") List<String> baseIds,
            @Param("profileId") String profileId);

    /**
     * 过滤出当前仍属于文档活动版本且未软删除的有效分片 ID 集合。
     */
    @Select("""
            <script>
            SELECT c.id
            FROM knowledge_chunks c
            JOIN knowledge_document_versions v ON v.id = c.version_id
            JOIN knowledge_documents d ON d.id = v.document_id AND d.active_version_id = v.id
            JOIN knowledge_bases kb ON kb.id = d.knowledge_base_id
            WHERE c.id IN
            <foreach collection="chunkIds" item="cid" open="(" separator="," close=")">
                #{cid}
            </foreach>
              AND d.deleted_time IS NULL
              AND kb.deleted_time IS NULL
              AND (kb.visibility_scope &lt;&gt; 'personal' OR d.owner_id = #{ownerId})
            </script>
            """)
    List<String> filterActiveChunkIds(
            @Param("ownerId") String ownerId, @Param("chunkIds") List<String> chunkIds);
}
