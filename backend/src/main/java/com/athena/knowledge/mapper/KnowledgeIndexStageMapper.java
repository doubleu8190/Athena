package com.athena.knowledge.mapper;

import java.util.List;
import org.apache.ibatis.annotations.*;

/** Durable, temporary index input. Removed only after a successful version publication. */
@Mapper
public interface KnowledgeIndexStageMapper {
    record Stage(String vectorJson, String indexedTitle) {}

    @Insert("""
            INSERT INTO knowledge_index_staging(chunk_id, vector_json, indexed_title)
            VALUES(#{chunkId}, CAST(#{vector} AS jsonb), #{title})
            ON CONFLICT(chunk_id) DO UPDATE SET vector_json=excluded.vector_json, indexed_title=excluded.indexed_title
            """)
    void save(@Param("chunkId") String chunkId, @Param("vector") String vector, @Param("title") String title);

    @Select("""
            SELECT s.vector_json::text AS vector_json, s.indexed_title
            FROM knowledge_index_staging s JOIN knowledge_chunks c ON c.id=s.chunk_id
            WHERE c.version_id=#{versionId} ORDER BY c.ordinal
            """)
    List<Stage> load(@Param("versionId") String versionId);

    @Delete("""
            DELETE FROM knowledge_index_staging s USING knowledge_chunks c
            WHERE s.chunk_id=c.id AND c.version_id=#{versionId}
            """)
    void deleteVersion(@Param("versionId") String versionId);
}
