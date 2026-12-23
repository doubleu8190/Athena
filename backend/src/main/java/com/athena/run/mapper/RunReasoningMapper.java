package com.athena.run.mapper;

import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RunReasoningMapper {

    @Insert("""
            INSERT INTO run_reasoning_rounds (run_id, round_no, content, created_at)
            VALUES (#{runId}, #{roundNo}, #{content}, CURRENT_TIMESTAMP)
            ON CONFLICT (run_id, round_no) DO NOTHING
            """)
    int insert(@Param("runId") String runId, @Param("roundNo") int roundNo,
            @Param("content") String content);

    @Select("SELECT round_no FROM run_reasoning_rounds WHERE run_id = #{runId} ORDER BY round_no ASC")
    List<Integer> listRoundNumbers(@Param("runId") String runId);

    @Select("""
            <script>
            SELECT DISTINCT run_id FROM run_reasoning_rounds
            WHERE run_id IN
            <foreach collection='runIds' item='runId' open='(' separator=',' close=')'>#{runId}</foreach>
            </script>
            """)
    List<String> listRunIdsWithReasoning(@Param("runIds") Collection<String> runIds);

    record RoundRow(int roundNo, String content, boolean hasMore) {}

    @Select("""
            WITH page AS (
                SELECT round_no, content
                FROM run_reasoning_rounds
                WHERE run_id = #{runId} AND round_no > #{afterRound}
                ORDER BY round_no
                LIMIT #{limit} + 1
            ), sized AS (
                SELECT round_no, content,
                       LEAD(round_no) OVER (ORDER BY round_no) IS NOT NULL AS has_more,
                       ROW_NUMBER() OVER (ORDER BY round_no) AS position,
                       SUM(6::bigint * octet_length(content) + 64) OVER (ORDER BY round_no) AS estimated_size
                FROM page
            )
            SELECT round_no, content, has_more
            FROM sized
            WHERE position = 1 OR (position <= #{limit} AND estimated_size <= 524288)
            ORDER BY round_no
            """)
    List<RoundRow> listPage(@Param("runId") String runId,
            @Param("afterRound") int afterRound, @Param("limit") int limit);
}
