package com.athena.file.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.file.entity.SessionFileEntity;

@Mapper
public interface SessionFileMapper extends BaseMapper<SessionFileEntity> {

    @Select("SELECT COUNT(*) FROM session_files WHERE session_id = #{sessionId}")
    long countBySessionId(@Param("sessionId") String sessionId);

    @Select(
            "SELECT * FROM session_files "
                    + "WHERE session_id = #{sessionId} AND owner_id = #{ownerId} "
                    + "AND source = 'upload' AND idempotency_key = #{idempotencyKey}")
    SessionFileEntity findUploadRequest(
            @Param("sessionId") String sessionId,
            @Param("ownerId") String ownerId,
            @Param("idempotencyKey") String idempotencyKey);

    @Select(
            "SELECT * FROM session_files "
                    + "WHERE source_tool_call_id = #{sourceToolCallId} AND output_index = #{outputIndex}")
    SessionFileEntity findByArtifactOrigin(
            @Param("sourceToolCallId") String sourceToolCallId,
            @Param("outputIndex") int outputIndex);

    @Select(
            "SELECT sf.* FROM session_files sf "
                    + "INNER JOIN sessions s ON s.id = sf.session_id "
                    + "WHERE sf.id = #{fileId} "
                    + "AND sf.session_id = #{sessionId} "
                    + "AND sf.owner_id = #{ownerId} "
                    + "AND s.owner_id = #{ownerId} "
                    + "AND s.deleted_at IS NULL")
    SessionFileEntity getVisible(
            @Param("sessionId") String sessionId,
            @Param("ownerId") String ownerId,
            @Param("fileId") String fileId);

    @Select(
            "<script>"
                    + "SELECT * FROM session_files "
                    + "WHERE session_id = #{sessionId} AND owner_id = #{ownerId} "
                    + "<if test='afterCreatedAt != null and afterId != null'>"
                    + "AND (created_at &gt; #{afterCreatedAt} "
                    + "OR (created_at = #{afterCreatedAt} AND id &gt; #{afterId})) "
                    + "</if>"
                    + "ORDER BY created_at ASC, id ASC "
                    + "LIMIT #{limitPlusOne}"
                    + "</script>")
    List<SessionFileEntity> listVisible(
            @Param("sessionId") String sessionId,
            @Param("ownerId") String ownerId,
            @Param("afterCreatedAt") Instant afterCreatedAt,
            @Param("afterId") String afterId,
            @Param("limitPlusOne") int limitPlusOne);

    /**
     * 离线文件维护专用：批量查询仍被任意业务表引用的对象存储键，防止误删活跃对象。
     */
    @Select(
            "<script>"
                    + "SELECT object_key FROM session_files WHERE object_key IN "
                    + "<foreach collection='keys' item='k' open='(' separator=',' close=')'>#{k}</foreach> "
                    + "UNION "
                    + "SELECT extracted_text_object_key FROM session_files WHERE extracted_text_object_key IN "
                    + "<foreach collection='keys' item='k' open='(' separator=',' close=')'>#{k}</foreach> "
                    + "UNION "
                    + "SELECT object_key FROM skill_versions WHERE object_key IN "
                    + "<foreach collection='keys' item='k' open='(' separator=',' close=')'>#{k}</foreach> "
                    + "UNION "
                    + "SELECT log_object_key FROM skill_executions WHERE log_object_key IN "
                    + "<foreach collection='keys' item='k' open='(' separator=',' close=')'>#{k}</foreach> "
                    + "UNION "
                    + "SELECT object_key FROM knowledge_sources WHERE object_key IN "
                    + "<foreach collection='keys' item='k' open='(' separator=',' close=')'>#{k}</foreach>"
                    + "</script>")
    List<String> findReferencedObjectKeys(@Param("keys") List<String> keys);
}
