package com.athena.eval.mapper;

import com.athena.eval.entity.EvalTrialEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EvalTrialMapper extends BaseMapper<EvalTrialEntity> {

        @Select("SELECT COUNT(*) FROM tool_call_audit c JOIN graph_runs r ON r.id = c.run_id "
                        + "WHERE r.origin = 'eval' AND r.eval_trial_id = #{trialId}")
        long countEvalTrialCalls(@Param("trialId") String trialId);

        @Select("""
                        UPDATE eval_trials SET status = #{toStatus}
                        WHERE id = (
                            SELECT t.id FROM eval_trials t
                            JOIN eval_runs r ON r.id = t.eval_run_id
                            WHERE t.status = #{fromStatus}
                              AND r.status IN ('queued', 'running')
                            ORDER BY t.created_at ASC, t.id ASC
                            FOR UPDATE OF t SKIP LOCKED
                            LIMIT 1
                        )
                        RETURNING *
                        """)
        @ResultMap("mybatis-plus_EvalTrialEntity")
        EvalTrialEntity claimNextTrial(
                        @Param("fromStatus") String fromStatus, @Param("toStatus") String toStatus);

        default EvalTrialEntity claimNextPendingTrial() {
                return claimNextTrial("pending", "running");
        }

        default EvalTrialEntity claimNextAwaitingGradingTrial() {
                return claimNextTrial("awaiting_grading", "grading");
        }

        @Update("UPDATE eval_trials SET status = 'cancelled', finished_at = NOW() "
                        + "WHERE eval_run_id = #{evalRunId} AND status IN ('pending', 'awaiting_grading')")
        int cancelPendingTrials(@Param("evalRunId") String evalRunId);

        @Update("UPDATE graph_runs r SET "
                        + "status = 'FAILED', "
                        + "error_code = #{errorCode}, "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = COALESCE(r.finished_at, #{now}), "
                        + "updated_at = #{now} "
                        + "FROM eval_trials t "
                        + "WHERE r.eval_trial_id = t.id "
                        + "AND r.origin = 'eval' "
                        + "AND t.status IN ('completed', 'failed', 'timeout', 'cancelled') "
                        + "AND r.status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING')")
        int reclaimOrphanedEvalRuns(
                        @Param("errorCode") String errorCode, @Param("now") Instant now);

        @Update("UPDATE tool_call_audit tc SET "
                        + "status = 'FAILED', "
                        + "error_code = #{errorCode} "
                        + "FROM graph_runs r "
                        + "JOIN eval_trials t ON t.id = r.eval_trial_id "
                        + "WHERE tc.run_id = r.id "
                        + "AND r.origin = 'eval' "
                        + "AND t.status IN ('completed', 'failed', 'timeout', 'cancelled') "
                        + "AND tc.status IN ('PENDING_APPROVAL', 'EXECUTING')")
        int reclaimOrphanedEvalToolCalls(
                        @Param("errorCode") String errorCode, @Param("now") Instant now);

        @Update("UPDATE interrupt_tickets it SET "
                        + "status = 'CANCELLED', "
                        + "resolved_at = COALESCE(it.resolved_at, #{now}) "
                        + "FROM graph_runs r "
                        + "JOIN eval_trials t ON t.id = r.eval_trial_id "
                        + "WHERE it.run_id = r.id "
                        + "AND r.origin = 'eval' "
                        + "AND t.status IN ('completed', 'failed', 'timeout', 'cancelled') "
                        + "AND it.status = 'PENDING'")
        int reclaimOrphanedEvalInputRequests(@Param("now") Instant now);
}
