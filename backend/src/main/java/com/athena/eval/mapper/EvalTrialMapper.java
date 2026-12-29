package com.athena.eval.mapper;

import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalTrialStatus;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.List;

@Mapper
public interface EvalTrialMapper extends BaseMapper<EvalTrialEntity> {

    @Select(
            "SELECT COUNT(*) FROM tool_call_audit c JOIN graph_runs r ON r.id = c.run_id "
                    + "WHERE r.origin = 'eval' AND r.eval_trial_id = #{trialId}")
    long countEvalTrialCalls(@Param("trialId") String trialId);

    @Select(
            """
            UPDATE eval_trials
            SET status = #{toStatus},
                worker_id = #{workerId},
                claimed_at = #{now},
                lease_expires_at = #{leaseExpiresAt},
                attempt_count = attempt_count + 1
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
    @Nullable
    EvalTrialEntity claimNextTrial(
            @Param("fromStatus") String fromStatus,
            @Param("toStatus") String toStatus,
            @Param("workerId") String workerId,
            @Param("now") Instant now,
            @Param("leaseExpiresAt") Instant leaseExpiresAt);

    @Nullable
    default EvalTrialEntity claimNextPendingTrial(
            String workerId, Instant now, Instant leaseExpiresAt) {
        return claimNextTrial("pending", "running", workerId, now, leaseExpiresAt);
    }

    @Nullable
    default EvalTrialEntity claimNextAwaitingGradingTrial(
            String workerId, Instant now, Instant leaseExpiresAt) {
        return claimNextTrial("awaiting_grading", "grading", workerId, now, leaseExpiresAt);
    }

    @Select(
            """
            UPDATE eval_trials
            SET lease_expires_at = #{leaseExpiresAt}
            WHERE id = #{trialId}
              AND worker_id = #{workerId}
              AND status IN ('running', 'grading')
            RETURNING id
            """)
    @Nullable
    String renewLease(
            @Param("trialId") String trialId,
            @Param("workerId") String workerId,
            @Param("leaseExpiresAt") Instant leaseExpiresAt);

    @Select(
            """
            UPDATE eval_trials
            SET status = 'failed',
                error_message = #{errorCode},
                auto_passed = false,
                final_passed = false,
                finished_at = #{now},
                worker_id = NULL,
                lease_expires_at = NULL
            WHERE status IN ('running', 'grading')
              AND lease_expires_at IS NOT NULL
              AND lease_expires_at < #{now}
            RETURNING eval_run_id
            """)
    List<String> failExpiredLeaseTrials(
            @Param("errorCode") String errorCode, @Param("now") Instant now);

    default int updateTrialIfLeaseHeld(
            EvalTrialEntity trial,
            EvalTrialStatus expectedStatus,
            @Nullable String expectedWorkerId) {
        UpdateWrapper<EvalTrialEntity> wrapper = new UpdateWrapper<>();
        wrapper.eq("id", trial.getId()).eq("status", expectedStatus.value());
        if (expectedWorkerId == null) {
            wrapper.isNull("worker_id");
        } else {
            wrapper.eq("worker_id", expectedWorkerId);
        }
        // MyBatis-Plus 同时写入实体非空字段与 Wrapper 的 set，先清空租约字段避免重复列赋值
        trial.setWorkerId(null);
        trial.setLeaseExpiresAt(null);
        wrapper.set("worker_id", null).set("lease_expires_at", null);
        return update(trial, wrapper);
    }

    @Update(
            "UPDATE eval_trials SET status = 'cancelled', finished_at = NOW() WHERE eval_run_id ="
                    + " #{evalRunId} AND status IN ('pending', 'awaiting_grading')")
    int cancelPendingTrials(@Param("evalRunId") String evalRunId);

    @Update(
            "UPDATE graph_runs r SET status = 'FAILED', error_code = #{errorCode}, worker_id ="
                + " NULL, lease_expires_at = NULL, finished_at = COALESCE(r.finished_at, #{now}),"
                + " updated_at = #{now} FROM eval_trials t WHERE r.eval_trial_id = t.id AND"
                + " r.origin = 'eval' AND t.status IN ('completed', 'failed', 'timeout',"
                + " 'cancelled') AND r.status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION',"
                + " 'CANCELLING')")
    int reclaimOrphanedEvalRuns(@Param("errorCode") String errorCode, @Param("now") Instant now);

    @Update(
            "UPDATE tool_call_audit tc SET "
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

    @Update(
            "UPDATE interrupt_tickets it SET "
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
