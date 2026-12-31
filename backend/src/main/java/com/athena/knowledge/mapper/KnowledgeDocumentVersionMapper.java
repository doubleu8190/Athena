package com.athena.knowledge.mapper;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;

/**
 * 知识库文档版本 Mapper（knowledge_document_versions）。
 */
@Mapper
public interface KnowledgeDocumentVersionMapper extends BaseMapper<KnowledgeDocumentVersionEntity> {

    /**
     * 加行锁查询指定文档的版本记录。
     */
    @Select("""
            SELECT * FROM knowledge_document_versions
            WHERE id = #{versionId} AND document_id = #{documentId}
            FOR UPDATE
            """)
    KnowledgeDocumentVersionEntity lockByIdAndDocumentId(
            @Param("versionId") String versionId, @Param("documentId") String documentId);

    /**
     * 查询文档最新版本 ID（按创建时间与 ID 倒序）。
     */
    @Select("""
            SELECT id
            FROM knowledge_document_versions
            WHERE document_id = #{documentId}
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """)
    String findLatestVersionId(@Param("documentId") String documentId);

    /**
     * 批量查询各文档最新版本的元数据：按创建时间与 ID 倒序为每个文档保留首条，且不读取 source_text 大文本列。
     */
    @Select("""
            <script>
            SELECT DISTINCT ON (document_id)
                id, document_id, owner_id, source_id, content_sha256, embedding_profile_id,
                status, error_code, warnings, chunk_count, created_at, completed_at
            FROM knowledge_document_versions
            WHERE document_id IN
                <foreach collection="documentIds" item="documentId" open="(" separator="," close=")">
                    #{documentId}
                </foreach>
            ORDER BY document_id, created_at DESC, id DESC
            </script>
            """)
    @Results({
            @Result(column = "warnings", property = "warnings", typeHandler = StringListJsonbTypeHandler.class)
    })
    List<KnowledgeDocumentVersionEntity> findLatestVersions(
            @Param("documentIds") List<String> documentIds);

    /**
     * 版本来源元信息投影（不读取 source_text 大文本内容）。
     */
    record VersionSourceMeta(
            String versionId,
            String sourceKind,
            String sourceFilename,
            String sourceMimeType,
            Integer sourceSizeBytes) {
    }

    /**
     * 批量查询版本的来源类型、文件名、MIME 与字节大小。
     */
    @Select("""
            <script>
            SELECT v.id AS version_id,
                   CASE WHEN v.source_id IS NOT NULL THEN 'file' ELSE 'text' END AS source_kind,
                   s.filename AS source_filename,
                   CASE WHEN v.source_id IS NOT NULL THEN s.mime_type ELSE 'text/plain; charset=utf-8' END AS source_mime_type,
                   COALESCE(s.size_bytes, octet_length(v.source_text)) AS source_size_bytes
            FROM knowledge_document_versions v
            LEFT JOIN knowledge_sources s ON s.id = v.source_id
            WHERE v.id IN
                <foreach collection="versionIds" item="versionId" open="(" separator="," close=")">
                    #{versionId}
                </foreach>
            </script>
            """)
    List<VersionSourceMeta> findSourceMetaByVersionIds(
            @Param("versionIds") List<String> versionIds);

    /**
     * 显式将版本推进到 ready 并清空 error_code。
     */
    @Update("""
            UPDATE knowledge_document_versions
            SET status = 'ready',
                error_code = NULL,
                completed_at = #{completedAt}
            WHERE id = #{versionId}
              AND document_id = #{documentId}
            """)
    int markReady(
            @Param("versionId") String versionId,
            @Param("documentId") String documentId,
            @Param("completedAt") Instant completedAt);

    /**
     * 显式将版本推进到 failed 并记录错误码。
     */
    @Update("""
            UPDATE knowledge_document_versions
            SET status = 'failed',
                error_code = #{errorCode},
                completed_at = #{completedAt}
            WHERE id = #{versionId}
              AND document_id = #{documentId}
            """)
    int markFailed(
            @Param("versionId") String versionId,
            @Param("documentId") String documentId,
            @Param("errorCode") String errorCode,
            @Param("completedAt") Instant completedAt);

    /**
     * 手动重试时显式重置版本状态并清空 error_code / completed_at；若已有持久化切片则保留 chunk_count 与 warnings。
     */
    @Update("""
            UPDATE knowledge_document_versions
            SET status = 'queued',
                error_code = NULL,
                warnings = CASE
                    WHEN EXISTS (SELECT 1 FROM knowledge_chunks WHERE version_id = #{versionId})
                    THEN warnings
                    ELSE '[]'::jsonb
                END,
                chunk_count = CASE
                    WHEN EXISTS (SELECT 1 FROM knowledge_chunks WHERE version_id = #{versionId})
                    THEN chunk_count
                    ELSE 0
                END,
                completed_at = NULL,
                embedding_profile_id = #{embeddingProfileId}
            WHERE id = #{versionId}
              AND document_id = #{documentId}
            """)
    int resetForRetry(
            @Param("versionId") String versionId,
            @Param("documentId") String documentId,
            @Param("embeddingProfileId") String embeddingProfileId);
}
