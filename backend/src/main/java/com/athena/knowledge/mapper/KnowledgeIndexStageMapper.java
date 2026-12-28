package com.athena.knowledge.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Durable, temporary index input. Removed only after a successful version
 * publication.
 */
@Mapper
public interface KnowledgeIndexStageMapper {
        record Stage(String vector, String indexedTitle) {
        }

        record StageInsertRow(String chunkId, String vector, String title) {
        }

        default void saveBatch(List<StageInsertRow> rows) {
                if (rows == null || rows.isEmpty()) {
                        return;
                }
                saveBatchInternal(rows);
        }

        @Insert("""
                        <script>
                        INSERT INTO knowledge_index_staging(chunk_id, vector, indexed_title)
                        VALUES
                        <foreach collection="rows" item="row" separator=",">
                            (#{row.chunkId}, CAST(#{row.vector} AS jsonb), #{row.title})
                        </foreach>
                        ON CONFLICT(chunk_id) DO UPDATE SET vector=excluded.vector, indexed_title=excluded.indexed_title
                        </script>
                        """)
        void saveBatchInternal(@Param("rows") List<StageInsertRow> rows);

        @Select("""
                        SELECT s.vector::text AS vector, s.indexed_title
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
