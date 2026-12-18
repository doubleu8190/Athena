package com.athena.eval.mapper;

import com.athena.eval.entity.EvalRunEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EvalRunMapper extends BaseMapper<EvalRunEntity> {
    @Update("UPDATE eval_runs SET status = 'running', started_at = #{now}, updated_at = #{now} "
            + "WHERE id = #{id} AND status = 'queued'")
    int markStarted(@Param("id") String id, @Param("now") Instant now);

    @Select("SELECT id FROM eval_runs WHERE id = #{id} FOR UPDATE")
    String lockRun(@Param("id") String id);

    @Select("SELECT id FROM eval_datasets WHERE id = #{id} FOR UPDATE")
    String lockDataset(@Param("id") String id);

    @Select("""
            <script>
            SELECT COUNT(*) AS run_count,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_trials')::bigint, 0)), 0) AS trial_count,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_input_tokens')::bigint, 0)), 0) AS input_tokens,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_output_tokens')::bigint, 0)), 0) AS output_tokens,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_cost_usd')::numeric, 0)), 0) AS total_cost_usd
            FROM eval_runs
            WHERE created_at &gt;= #{since}
            <if test="datasetId != null">AND dataset_id = #{datasetId}</if>
            </script>
            """)
    EvalCostTotalsRow selectCostTotals(
            @Param("since") Instant since, @Param("datasetId") String datasetId);

    @Select("""
            <script>
            SELECT to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD') AS bucket_date,
                   COUNT(*) AS run_count,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_trials')::bigint, 0)), 0) AS trial_count,
                   COALESCE(SUM(COALESCE((summary_metrics->>'completed_trials')::bigint, 0)), 0) AS completed_trials,
                   COALESCE(SUM(COALESCE((summary_metrics->>'passed_trials')::bigint, 0)), 0) AS passed_trials,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_input_tokens')::bigint, 0)), 0) AS input_tokens,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_output_tokens')::bigint, 0)), 0) AS output_tokens,
                   COALESCE(SUM(COALESCE((summary_metrics->>'total_cost_usd')::numeric, 0)), 0) AS total_cost_usd
            FROM eval_runs
            WHERE created_at &gt;= #{since}
            <if test="datasetId != null">AND dataset_id = #{datasetId}</if>
            GROUP BY bucket_date
            ORDER BY bucket_date ASC
            </script>
            """)
    List<EvalCostDailyRow> selectCostDaily(
            @Param("since") Instant since, @Param("datasetId") String datasetId);

    @Select("""
            <script>
            SELECT r.dataset_id AS dataset_id,
                   COALESCE(d.name, r.dataset_id) AS dataset_name,
                   COUNT(*) AS run_count,
                   COALESCE(SUM(COALESCE((r.summary_metrics->>'total_trials')::bigint, 0)), 0) AS trial_count,
                   COALESCE(SUM(COALESCE((r.summary_metrics->>'total_input_tokens')::bigint, 0)), 0) AS input_tokens,
                   COALESCE(SUM(COALESCE((r.summary_metrics->>'total_output_tokens')::bigint, 0)), 0) AS output_tokens,
                   COALESCE(SUM(COALESCE((r.summary_metrics->>'total_cost_usd')::numeric, 0)), 0) AS total_cost_usd
            FROM eval_runs r
            LEFT JOIN eval_datasets d ON d.id = r.dataset_id
            WHERE r.created_at &gt;= #{since}
            <if test="datasetId != null">AND r.dataset_id = #{datasetId}</if>
            GROUP BY r.dataset_id, d.name
            ORDER BY COALESCE(SUM(COALESCE((r.summary_metrics->>'total_cost_usd')::numeric, 0)), 0) DESC,
                     (COALESCE(SUM(COALESCE((r.summary_metrics->>'total_input_tokens')::bigint, 0)), 0)
                      + COALESCE(SUM(COALESCE((r.summary_metrics->>'total_output_tokens')::bigint, 0)), 0)) DESC,
                     r.dataset_id ASC
            </script>
            """)
    List<EvalCostDatasetRow> selectCostByDataset(
            @Param("since") Instant since, @Param("datasetId") String datasetId);

    record EvalCostTotalsRow(
            long runCount,
            long trialCount,
            long inputTokens,
            long outputTokens,
            BigDecimal totalCostUsd) {
    }

    record EvalCostDailyRow(
            String bucketDate,
            long runCount,
            long trialCount,
            long completedTrials,
            long passedTrials,
            long inputTokens,
            long outputTokens,
            BigDecimal totalCostUsd) {
    }

    record EvalCostDatasetRow(
            String datasetId,
            String datasetName,
            long runCount,
            long trialCount,
            long inputTokens,
            long outputTokens,
            BigDecimal totalCostUsd) {
    }
}
