package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunUsage;

@Mapper
public interface RunMapper extends BaseMapper<RunEntity> {

        /**
         * 锁定指定用户的 Run 记录。
         */
        @Select("SELECT * FROM runs "
                        + "WHERE id = #{runId} AND session_id = #{sessionId} AND owner_id = #{ownerId} "
                        + "FOR UPDATE")
        @ResultMap("mybatis-plus_RunEntity")
        RunEntity selectByIdSessionOwnerForUpdate(
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId,
                        @Param("ownerId") String ownerId);

        /**
         * 无锁查询指定用户的 Run 记录。
         */
        @Select("SELECT r.*, EXISTS (SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = r.id) AS has_reasoning "
                        + "FROM runs r WHERE id = #{runId} AND session_id = #{sessionId} AND owner_id = #{ownerId}")
        @ResultMap("mybatis-plus_RunEntity")
        RunEntity selectByIdSessionOwner(
                        @Param("runId") String runId,
                        @Param("sessionId") String sessionId,
                        @Param("ownerId") String ownerId);

        /**
         * 游标分页查询主 Run（depth = 0）列表。
         */
        @Select("<script>"
                        + "SELECT r.*, EXISTS (SELECT 1 FROM run_reasoning_rounds rr WHERE rr.run_id = r.id) AS has_reasoning "
                        + "FROM runs r "
                        + "WHERE session_id = #{sessionId} AND owner_id = #{ownerId} AND depth = 0 "
                        + "<if test='cursorCreatedAt != null and cursorId != null'>"
                        + "AND (created_at &lt; #{cursorCreatedAt} "
                        + "     OR (created_at = #{cursorCreatedAt} AND id &lt; #{cursorId})) "
                        + "</if>"
                        + "ORDER BY created_at DESC, id DESC "
                        + "LIMIT #{limitPlusOne}"
                        + "</script>")
        @ResultMap("mybatis-plus_RunEntity")
        List<RunEntity> listRunsCursor(
                        @Param("sessionId") String sessionId,
                        @Param("ownerId") String ownerId,
                        @Param("cursorCreatedAt") Instant cursorCreatedAt,
                        @Param("cursorId") String cursorId,
                        @Param("limitPlusOne") int limitPlusOne);

        @Select("<script>"
                        + "SELECT id FROM runs "
                        + "WHERE session_id = #{sessionId} AND depth > 0 "
                        + "AND id IN "
                        + "<foreach collection='runIds' item='runId'"
                        + " open='(' separator=',' close=')'>#{runId}</foreach> "
                        + "LIMIT #{limit}"
                        + "</script>")
        List<String> selectSubagentRunIds(
                        @Param("sessionId") String sessionId,
                        @Param("runIds") Collection<String> runIds,
                        @Param("limit") int limit);

        /**
         * 查询会话最新一条主 Run（用于重试前置校验）。
         */
        @Select("SELECT * FROM runs "
                        + "WHERE session_id = #{sessionId} AND owner_id = #{ownerId} AND depth = 0 "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1")
        @ResultMap("mybatis-plus_RunEntity")
        RunEntity selectLatestMainRun(
                        @Param("sessionId") String sessionId, @Param("ownerId") String ownerId);

        @Select("SELECT id FROM runs WHERE id = #{runId} AND status = 'running' "
                        + "AND worker_id = #{workerId} AND execution_epoch = #{epoch} FOR UPDATE")
        String lockActiveLeaseOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch);

        /**
         * PostgreSQL FOR UPDATE SKIP LOCKED 队列抢占下一条 queued Run。
         */
        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'running', "
                        + "execution_epoch = execution_epoch + 1, "
                        + "worker_id = #{workerId}, "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "execution_started_at = db_now.ts, "
                        + "execution_deadline_at = db_now.ts + make_interval(secs => CASE "
                        + "    WHEN timeout_seconds IS NOT NULL AND timeout_seconds > 0 "
                        + "    THEN timeout_seconds "
                        + "    ELSE #{executionSeconds} "
                        + "END), "
                        + "first_started_at = COALESCE(first_started_at, db_now.ts), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = ("
                        + "    SELECT id FROM runs "
                        + "    WHERE status = 'queued' AND origin = 'user' "
                        + "    ORDER BY queued_at ASC, id ASC "
                        + "    FOR UPDATE SKIP LOCKED "
                        + "    LIMIT 1"
                        + ") "
                        + "RETURNING runs.*")
        @ResultMap("mybatis-plus_RunEntity")
        RunEntity claimNextQueuedRun(
                        @Param("workerId") String workerId,
                        @Param("leaseSeconds") int leaseSeconds,
                        @Param("executionSeconds") int executionSeconds);

        /**
         * 抢占指定的评测 Run（origin = 'eval'），供 EvalTrialRunner 同步驱动执行。
         */
        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'running', "
                        + "execution_epoch = execution_epoch + 1, "
                        + "worker_id = #{workerId}, "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "execution_started_at = db_now.ts, "
                        + "execution_deadline_at = CASE "
                        + "    WHEN timeout_seconds IS NOT NULL AND timeout_seconds > 0 "
                        + "    THEN LEAST(db_now.ts + make_interval(secs => #{executionSeconds}), "
                        + "               db_now.ts + make_interval(secs => timeout_seconds)) "
                        + "    ELSE db_now.ts + make_interval(secs => #{executionSeconds}) "
                        + "END, "
                        + "first_started_at = COALESCE(first_started_at, db_now.ts), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = #{runId} AND runs.status = 'queued' AND runs.origin = 'eval' "
                        + "RETURNING runs.*")
        @ResultMap("mybatis-plus_RunEntity")
        RunEntity claimEvalRunById(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("leaseSeconds") int leaseSeconds,
                        @Param("executionSeconds") int executionSeconds);

        /**
         * 终结指定评测 Trial 下尚未进入终态的所有父/子 Run（防止超时或异常退出后遗留不可调度的孤儿 Run）。
         */
        @Update("UPDATE runs SET "
                        + "status = 'failed', "
                        + "error_code = #{errorCode}, "
                        + "finished_at = COALESCE(finished_at, #{now}), "
                        + "updated_at = #{now} "
                        + "WHERE eval_trial_id = #{evalTrialId} AND origin = 'eval' "
                        + "AND status IN ('queued', 'running', 'waiting_for_input', "
                        + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')")
        int failUnfinishedEvalRuns(
                        @Param("evalTrialId") String evalTrialId,
                        @Param("errorCode") String errorCode,
                        @Param("now") Instant now);

        /**
         * 终结指定评测 Trial 下仍处于执行中或待审批的工具调用记录。
         */
        @Update("UPDATE run_tool_calls tc SET "
                        + "status = 'failed', "
                        + "error_code = #{errorCode}, "
                        + "finished_at = COALESCE(tc.finished_at, #{now}) "
                        + "FROM runs r "
                        + "WHERE tc.run_id = r.id "
                        + "AND r.eval_trial_id = #{evalTrialId} "
                        + "AND r.origin = 'eval' "
                        + "AND tc.status IN ('pending_approval', 'approved', 'executing')")
        int failUnfinishedEvalToolCalls(
                        @Param("evalTrialId") String evalTrialId,
                        @Param("errorCode") String errorCode,
                        @Param("now") Instant now);

        /**
         * 关闭指定评测 Trial 下仍处于 pending 状态的待用户输入请求。
         */
        @Update("UPDATE run_input_requests ir SET "
                        + "status = 'closed', "
                        + "closed_at = COALESCE(ir.closed_at, #{now}) "
                        + "FROM runs r "
                        + "WHERE ir.run_id = r.id "
                        + "AND r.eval_trial_id = #{evalTrialId} "
                        + "AND r.origin = 'eval' "
                        + "AND ir.status = 'pending'")
        int closePendingEvalInputRequests(
                        @Param("evalTrialId") String evalTrialId, @Param("now") Instant now);

        /**
         * 后台补偿回收：终结关联 Trial 已进入终态但因临时异常遗留的未结束评测 Run。
         */
        @Update("UPDATE runs r SET "
                        + "status = 'failed', "
                        + "error_code = #{errorCode}, "
                        + "finished_at = COALESCE(r.finished_at, #{now}), "
                        + "updated_at = #{now} "
                        + "FROM eval_trials t "
                        + "WHERE r.eval_trial_id = t.id "
                        + "AND r.origin = 'eval' "
                        + "AND t.status IN ('completed', 'failed', 'timeout', 'cancelled') "
                        + "AND r.status IN ('queued', 'running', 'waiting_for_input', "
                        + "'waiting_for_approval', 'waiting_for_subagents', 'cancelling')")
        int reclaimOrphanedEvalRuns(
                        @Param("errorCode") String errorCode, @Param("now") Instant now);

        /**
         * 后台补偿回收：终结关联 Trial 已进入终态但仍未结束的评测工具调用。
         */
        @Update("UPDATE run_tool_calls tc SET "
                        + "status = 'failed', "
                        + "error_code = #{errorCode}, "
                        + "finished_at = COALESCE(tc.finished_at, #{now}) "
                        + "FROM runs r "
                        + "JOIN eval_trials t ON t.id = r.eval_trial_id "
                        + "WHERE tc.run_id = r.id "
                        + "AND r.origin = 'eval' "
                        + "AND t.status IN ('completed', 'failed', 'timeout', 'cancelled') "
                        + "AND tc.status IN ('pending_approval', 'approved', 'executing')")
        int reclaimOrphanedEvalToolCalls(
                        @Param("errorCode") String errorCode, @Param("now") Instant now);

        /**
         * 后台补偿回收：关闭关联 Trial 已进入终态但仍处于 pending 的用户输入请求。
         */
        @Update("UPDATE run_input_requests ir SET "
                        + "status = 'closed', "
                        + "closed_at = COALESCE(ir.closed_at, #{now}) "
                        + "FROM runs r "
                        + "JOIN eval_trials t ON t.id = r.eval_trial_id "
                        + "WHERE ir.run_id = r.id "
                        + "AND r.origin = 'eval' "
                        + "AND t.status IN ('completed', 'failed', 'timeout', 'cancelled') "
                        + "AND ir.status = 'pending'")
        int reclaimOrphanedEvalInputRequests(@Param("now") Instant now);

        /**
         * 租约心跳续期（仅当仍归属当前 worker 且代次未变化时生效）。
         */
        @Update("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = #{runId} AND runs.worker_id = #{workerId} "
                        + "AND runs.execution_epoch = #{executionEpoch} "
                        + "AND runs.status IN ('running', 'cancelling') "
                        + "AND runs.lease_expires_at > db_now.ts "
                        + "AND (runs.execution_deadline_at IS NULL OR runs.execution_deadline_at > db_now.ts)")
        int renewLease(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("leaseSeconds") int leaseSeconds);

        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = #{runId} AND runs.worker_id = #{workerId} "
                        + "AND runs.execution_epoch = #{executionEpoch} "
                        + "AND (runs.status = 'running' "
                        + "     OR (runs.status = 'cancelling' "
                        + "         AND runs.cancel_requested_at IS NOT NULL "
                        + "         AND runs.cancel_requested_at + make_interval(secs => #{cancelGraceSeconds}) > db_now.ts)) "
                        + "AND runs.lease_expires_at > db_now.ts "
                        + "AND (runs.execution_deadline_at IS NULL OR runs.execution_deadline_at > db_now.ts) "
                        + "RETURNING runs.status")
        RunStatus renewLeaseAndGetStatus(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("leaseSeconds") int leaseSeconds,
                        @Param("cancelGraceSeconds") int cancelGraceSeconds);

        /**
         * 回收已过期租约的 cancelling Run 为 cancelled 终态并返回受影响行。
         */
        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'cancelled', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = db_now.ts, "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.status = 'cancelling' AND runs.origin = 'user' "
                        + "AND runs.lease_expires_at IS NOT NULL AND runs.lease_expires_at < db_now.ts "
                        + "RETURNING runs.*")
        @ResultMap("mybatis-plus_RunEntity")
        List<RunEntity> reclaimExpiredCancellingRuns();

        /**
         * 回收超过总执行截止时间的 running Run 为 failed 终态并返回受影响行。
         */
        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'failed', "
                        + "error_code = 'run_execution_timeout', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = db_now.ts, "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.status = 'running' AND runs.origin = 'user' "
                        + "AND runs.execution_deadline_at IS NOT NULL AND runs.execution_deadline_at <= db_now.ts "
                        + "RETURNING runs.*")
        @ResultMap("mybatis-plus_RunEntity")
        List<RunEntity> failDeadlineExceededRuns();

        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'failed', "
                        + "error_code = 'run_worker_lost', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = db_now.ts, "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.status = 'running' AND runs.origin = 'user' "
                        + "AND runs.lease_expires_at IS NOT NULL AND runs.lease_expires_at < db_now.ts "
                        + "AND (runs.execution_deadline_at IS NULL OR runs.execution_deadline_at > db_now.ts) "
                        + "RETURNING runs.*")
        @ResultMap("mybatis-plus_RunEntity")
        List<RunEntity> failLeaseExpiredRuns();

        /**
         * 原子递增事件序号并返回递增后的新序号。
         */
        @Select("UPDATE runs SET event_sequence = event_sequence + 1, updated_at = #{now} "
                        + "WHERE id = #{runId} RETURNING event_sequence")
        Long incrementAndGetEventSequence(@Param("runId") String runId, @Param("now") Instant now);

        /**
         * 查询 Run 是否处于取消请求中或已终止。
         */
        @Select("SELECT status FROM runs WHERE id = #{runId}")
        RunStatus selectStatusById(@Param("runId") String runId);

        /**
         * 仅在仍持有当前租约（worker_id + execution_epoch）、处于 running 状态且未达单 Run 最大 LLM 请求次数上限时递增
         * LLM 请求计数。
         */
        @Update("UPDATE runs SET llm_request_count = llm_request_count + 1, updated_at = #{now} "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} "
                        + "AND execution_epoch = #{executionEpoch} AND status = 'running' "
                        + "AND llm_request_count < LEAST(COALESCE(CASE WHEN max_llm_requests > 0 THEN max_llm_requests END, "
                        + RunModels.MAX_LLM_REQUESTS_PER_RUN
                        + "), "
                        + RunModels.MAX_LLM_REQUESTS_PER_RUN
                        + ")")
        int incrementLlmRequestCountIfOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("now") Instant now);

        /**
         * 仅在仍持有当前租约（worker_id + execution_epoch）且处于执行/取消中状态时持久化累计 Token 用量。
         */
        @Update("UPDATE runs SET "
                        + "usage = #{usage, typeHandler=com.athena.run.typehandler.RunUsageTypeHandler}, "
                        + "updated_at = #{now} "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} "
                        + "AND execution_epoch = #{executionEpoch} "
                        + "AND status IN ('running', 'cancelling')")
        int updateUsageIfOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("usage") RunUsage usage,
                        @Param("now") Instant now);

        /**
         * 仅在仍持有当前租约时将 Run 置为指定等待状态（waiting_for_approval / waiting_for_subagents）并释放租约。
         */
        @Update("UPDATE runs SET status = #{status}, worker_id = NULL, "
                        + "lease_expires_at = NULL, updated_at = #{now} "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} "
                        + "AND execution_epoch = #{executionEpoch} AND status = 'running'")
        int markWaitingStatusIfOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("status") RunStatus status,
                        @Param("now") Instant now);

        /**
         * 仅在仍持有当前租约且处于 running 状态时将 Run 置为 completed 终态。
         */
        @Update("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET status = 'completed', response_message_id = #{responseMessageId}, "
                        + "usage = #{usage, typeHandler=com.athena.run.typehandler.RunUsageTypeHandler}, "
                        + "worker_id = NULL, lease_expires_at = NULL, "
                        + "finished_at = db_now.ts, updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = #{runId} AND runs.worker_id = #{workerId} "
                        + "AND runs.execution_epoch = #{executionEpoch} AND runs.status = 'running' "
                        + "AND (runs.execution_deadline_at IS NULL OR runs.execution_deadline_at > db_now.ts)")
        int markCompletedIfOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("responseMessageId") String responseMessageId,
                        @Param("usage") RunUsage usage);

        /**
         * 使用数据库时钟将 running 状态的 Run 置为 cancelling。
         */
        @Update("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'cancelling', "
                        + "cancel_requested_at = COALESCE(runs.cancel_requested_at, db_now.ts), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = #{runId} AND runs.status = 'running'")
        int markCancellingById(@Param("runId") String runId);

        /**
         * 使用数据库时钟将非执行中且非终态的 Run 立即置为 cancelled。
         */
        @Update("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE runs SET "
                        + "status = 'cancelled', "
                        + "cancel_requested_at = COALESCE(runs.cancel_requested_at, db_now.ts), "
                        + "finished_at = db_now.ts, "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE runs.id = #{runId} "
                        + "AND runs.status NOT IN ('running', 'cancelling', 'completed', 'failed', 'cancelled')")
        int markCancelledImmediatelyById(@Param("runId") String runId);

        /**
         * 仅在仍持有当前租约时将 Run 置为 cancelled 终态。
         */
        @Update("UPDATE runs SET status = 'cancelled', worker_id = NULL, lease_expires_at = NULL, "
                        + "finished_at = #{now}, updated_at = #{now} "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} "
                        + "AND execution_epoch = #{executionEpoch} "
                        + "AND status IN ('running', 'cancelling')")
        int markCancelledIfOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("now") Instant now);

        /**
         * 仅在仍持有当前租约时将 Run 置为 failed 终态。
         */
        @Update("UPDATE runs SET status = 'failed', error_code = #{errorCode}, "
                        + "worker_id = NULL, lease_expires_at = NULL, "
                        + "finished_at = #{now}, updated_at = #{now} "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} "
                        + "AND execution_epoch = #{executionEpoch} "
                        + "AND status IN ('running', 'cancelling')")
        int markFailedIfOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("executionEpoch") long executionEpoch,
                        @Param("errorCode") String errorCode,
                        @Param("now") Instant now);

        /**
         * 按 ID 行级锁定 Run 记录。
         */
        @Select("SELECT * FROM runs WHERE id = #{runId} FOR UPDATE")
        @ResultMap("mybatis-plus_RunEntity")
        RunEntity selectByIdForUpdate(@Param("runId") String runId);

        /**
         * 按创建顺序查询父 Run 下的全部子 Run。
         */
        @Select("SELECT * FROM runs WHERE parent_run_id = #{parentRunId} ORDER BY created_at ASC, id ASC")
        @ResultMap("mybatis-plus_RunEntity")
        List<RunEntity> listByParentRunId(@Param("parentRunId") String parentRunId);

        /**
         * 按固定 ID 顺序锁定父 Run 下的全部子 Run，防止并发死锁。
         */
        @Select("SELECT * FROM runs WHERE parent_run_id = #{parentRunId} ORDER BY id ASC FOR UPDATE")
        @ResultMap("mybatis-plus_RunEntity")
        List<RunEntity> listByParentRunIdForUpdate(@Param("parentRunId") String parentRunId);

        /**
         * 统计父 Run 下的子 Run 总数。
         */
        @Select("SELECT COUNT(*) FROM runs WHERE parent_run_id = #{parentRunId}")
        long countByParentRunId(@Param("parentRunId") String parentRunId);

        /**
         * 统计父 Run 下尚未进入终态的子 Run 数量。
         */
        @Select("SELECT COUNT(*) FROM runs "
                        + "WHERE parent_run_id = #{parentRunId} "
                        + "AND status NOT IN ('completed', 'failed', 'cancelled')")
        long countActiveChildrenByParentRunId(@Param("parentRunId") String parentRunId);

        /**
         * 将处于 waiting_for_subagents 的父 Run 重新入队恢复执行。
         */
        @Update("UPDATE runs SET status = 'queued', queued_at = #{now}, updated_at = #{now} "
                        + "WHERE id = #{runId} AND status = 'waiting_for_subagents'")
        int resumeFromWaitingForSubagents(@Param("runId") String runId, @Param("now") Instant now);

        /**
         * 兜底扫描：查找所有子 Run 均已进入终态但自身仍滞留在 waiting_for_subagents 的父 Run ID。
         */
        @Select("SELECT p.id FROM runs p "
                        + "WHERE p.status = 'waiting_for_subagents' "
                        + "AND p.origin = 'user' "
                        + "AND NOT EXISTS ("
                        + "    SELECT 1 FROM runs c "
                        + "    WHERE c.parent_run_id = p.id "
                        + "    AND c.status NOT IN ('completed', 'failed', 'cancelled')"
                        + ") "
                        + "ORDER BY p.updated_at ASC "
                        + "LIMIT 50")
        List<String> listReadyWaitingParentRunIds();

        /**
         * 判断当前 Run 是否已请求取消/已取消，或子 Run 的父 Run 已失败/取消。
         */
        default boolean isRunOrParentCancelled(RunEntity run) {
                RunStatus status = selectStatusById(run.getId());
                if (status == RunStatus.CANCELLING || status == RunStatus.CANCELLED) {
                        return true;
                }
                if (!run.isSubagent() || run.getParentRunId() == null) {
                        return false;
                }
                RunStatus parentStatus = selectStatusById(run.getParentRunId());
                return parentStatus == RunStatus.FAILED
                                || parentStatus == RunStatus.CANCELLING
                                || parentStatus == RunStatus.CANCELLED;
        }
}
