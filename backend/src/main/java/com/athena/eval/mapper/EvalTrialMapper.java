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

    @Select("SELECT COUNT(*) FROM run_tool_calls c JOIN runs r ON r.id = c.run_id "
            + "WHERE r.origin = 'eval' AND r.eval_trial_id = #{trialId}")
    long countEvalTrialCalls(@Param("trialId") String trialId);

    /**
     * 使用 PostgreSQL FOR UPDATE SKIP LOCKED 抢占下一条待执行的 Trial（受 EvalWorkerScheduler 全局并发上限控制）。
     */
    @Select(
            "UPDATE eval_trials SET status = 'RUNNING' "
                    + "WHERE id = ("
                    + "    SELECT t.id FROM eval_trials t "
                    + "    JOIN eval_runs r ON r.id = t.eval_run_id "
                    + "    WHERE t.status = 'PENDING' "
                    + "      AND r.status IN ('QUEUED', 'RUNNING') "
                    + "    ORDER BY t.created_at ASC, t.id ASC "
                    + "    FOR UPDATE OF t SKIP LOCKED "
                    + "    LIMIT 1"
                    + ") "
                    + "RETURNING *")
    @ResultMap("mybatis-plus_EvalTrialEntity")
    EvalTrialEntity claimNextPendingTrial();

    /**
     * 取消指定 Run 下所有尚未开始执行的 PENDING Trial。
     */
    @Update(
            "UPDATE eval_trials SET status = 'CANCELLED', finished_at = NOW() "
                    + "WHERE eval_run_id = #{evalRunId} AND status = 'PENDING'")
    int cancelPendingTrials(@Param("evalRunId") String evalRunId);

    /**
     * 后台补偿回收：终结关联 Trial 已进入终态但因临时异常遗留的未结束评测 Run。
     */
    @Update(
            "UPDATE runs r SET "
                    + "status = 'failed', "
                    + "safe_error_code = #{errorCode}, "
                    + "finished_at = COALESCE(r.finished_at, #{now}), "
                    + "updated_at = #{now} "
                    + "FROM eval_trials t "
                    + "WHERE r.eval_trial_id = t.id "
                    + "AND r.origin = 'eval' "
                    + "AND t.status IN ('COMPLETED', 'FAILED', 'TIMEOUT', 'CANCELLED') "
                    + "AND r.status IN ('queued', 'running', 'waiting_for_input', "
                    + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')")
    int reclaimOrphanedEvalRuns(
            @Param("errorCode") String errorCode, @Param("now") Instant now);

    /**
     * 后台补偿回收：终结关联 Trial 已进入终态但仍未结束的评测工具调用。
     */
    @Update(
            "UPDATE run_tool_calls tc SET "
                    + "status = 'failed', "
                    + "safe_error_code = #{errorCode}, "
                    + "finished_at = COALESCE(tc.finished_at, #{now}) "
                    + "FROM runs r "
                    + "JOIN eval_trials t ON t.id = r.eval_trial_id "
                    + "WHERE tc.run_id = r.id "
                    + "AND r.origin = 'eval' "
                    + "AND t.status IN ('COMPLETED', 'FAILED', 'TIMEOUT', 'CANCELLED') "
                    + "AND tc.status IN ('pending_approval', 'approved', 'executing')")
    int reclaimOrphanedEvalToolCalls(
            @Param("errorCode") String errorCode, @Param("now") Instant now);

    /**
     * 后台补偿回收：关闭关联 Trial 已进入终态但仍处于 pending 的用户输入请求。
     */
    @Update(
            "UPDATE run_input_requests ir SET "
                    + "status = 'closed', "
                    + "closed_at = COALESCE(ir.closed_at, #{now}) "
                    + "FROM runs r "
                    + "JOIN eval_trials t ON t.id = r.eval_trial_id "
                    + "WHERE ir.run_id = r.id "
                    + "AND r.origin = 'eval' "
                    + "AND t.status IN ('COMPLETED', 'FAILED', 'TIMEOUT', 'CANCELLED') "
                    + "AND ir.status = 'pending'")
    int reclaimOrphanedEvalInputRequests(@Param("now") Instant now);
}
