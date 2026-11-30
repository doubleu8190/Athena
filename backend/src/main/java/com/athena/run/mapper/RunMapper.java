package com.athena.run.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.athena.run.entity.RunEntity;

@Mapper
public interface RunMapper extends BaseMapper<RunEntity> {

    /**
     * 锁定指定用户的 Run 记录。
     */
    @Select(
            "SELECT * FROM runs "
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
    @Select(
            "SELECT * FROM runs "
                    + "WHERE id = #{runId} AND session_id = #{sessionId} AND owner_id = #{ownerId}")
    @ResultMap("mybatis-plus_RunEntity")
    RunEntity selectByIdSessionOwner(
            @Param("runId") String runId,
            @Param("sessionId") String sessionId,
            @Param("ownerId") String ownerId);

    /**
     * 游标分页查询主 Run（depth = 0）列表。
     */
    @Select(
            "<script>"
                    + "SELECT * FROM runs "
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

    /**
     * 查询会话最新一条主 Run（用于重试前置校验）。
     */
    @Select(
            "SELECT * FROM runs "
                    + "WHERE session_id = #{sessionId} AND owner_id = #{ownerId} AND depth = 0 "
                    + "ORDER BY created_at DESC, id DESC LIMIT 1")
    @ResultMap("mybatis-plus_RunEntity")
    RunEntity selectLatestMainRun(
            @Param("sessionId") String sessionId, @Param("ownerId") String ownerId);

    /**
     * PostgreSQL FOR UPDATE SKIP LOCKED 队列抢占下一条 queued Run。
     */
    @Select(
            "UPDATE runs SET "
                    + "status = 'running', "
                    + "execution_epoch = execution_epoch + 1, "
                    + "worker_id = #{workerId}, "
                    + "lease_expires_at = #{leaseExpiresAt}, "
                    + "execution_started_at = #{now}, "
                    + "execution_deadline_at = #{executionDeadlineAt}, "
                    + "first_started_at = COALESCE(first_started_at, #{now}), "
                    + "updated_at = #{now} "
                    + "WHERE id = ("
                    + "    SELECT id FROM runs "
                    + "    WHERE status = 'queued' "
                    + "    ORDER BY queued_at ASC, id ASC "
                    + "    FOR UPDATE SKIP LOCKED "
                    + "    LIMIT 1"
                    + ") "
                    + "RETURNING *")
    @ResultMap("mybatis-plus_RunEntity")
    RunEntity claimNextQueuedRun(
            @Param("workerId") String workerId,
            @Param("now") Instant now,
            @Param("leaseExpiresAt") Instant leaseExpiresAt,
            @Param("executionDeadlineAt") Instant executionDeadlineAt);

    /**
     * 租约心跳续期（仅当仍归属当前 worker 且代次未变化时生效）。
     */
    @Update(
            "UPDATE runs SET lease_expires_at = #{leaseExpiresAt}, updated_at = #{now} "
                    + "WHERE id = #{runId} AND worker_id = #{workerId} "
                    + "AND execution_epoch = #{executionEpoch} "
                    + "AND status IN ('running', 'cancelling')")
    int renewLease(
            @Param("runId") String runId,
            @Param("workerId") String workerId,
            @Param("executionEpoch") long executionEpoch,
            @Param("now") Instant now,
            @Param("leaseExpiresAt") Instant leaseExpiresAt);

    /**
     * 回收已过期租约的 cancelling Run 为 cancelled 终态。
     */
    @Update(
            "UPDATE runs SET "
                    + "status = 'cancelled', "
                    + "worker_id = NULL, "
                    + "lease_expires_at = NULL, "
                    + "finished_at = #{now}, "
                    + "updated_at = #{now} "
                    + "WHERE status = 'cancelling' AND lease_expires_at IS NOT NULL AND lease_expires_at < #{now}")
    int reclaimExpiredCancellingRuns(@Param("now") Instant now);

    /**
     * 回收超过总执行截止时间的 running Run 为 failed 终态。
     */
    @Update(
            "UPDATE runs SET "
                    + "status = 'failed', "
                    + "safe_error_code = 'run_execution_timeout', "
                    + "worker_id = NULL, "
                    + "lease_expires_at = NULL, "
                    + "finished_at = #{now}, "
                    + "updated_at = #{now} "
                    + "WHERE status = 'running' AND lease_expires_at IS NOT NULL AND lease_expires_at < #{now} "
                    + "AND execution_deadline_at IS NOT NULL AND execution_deadline_at <= #{now}")
    int failDeadlineExceededRuns(@Param("now") Instant now);

    /**
     * 回收租约过期但未超总执行截止时间的 running Run 重新入队。
     */
    @Update(
            "UPDATE runs SET "
                    + "status = 'queued', "
                    + "worker_id = NULL, "
                    + "lease_expires_at = NULL, "
                    + "queued_at = #{now}, "
                    + "updated_at = #{now} "
                    + "WHERE status = 'running' AND lease_expires_at IS NOT NULL AND lease_expires_at < #{now} "
                    + "AND (execution_deadline_at IS NULL OR execution_deadline_at > #{now})")
    int requeueExpiredRunningRuns(@Param("now") Instant now);

    /**
     * 原子递增事件序号并返回递增后的新序号。
     */
    @Select(
            "UPDATE runs SET event_sequence = event_sequence + 1, updated_at = #{now} "
                    + "WHERE id = #{runId} RETURNING event_sequence")
    Long incrementAndGetEventSequence(@Param("runId") String runId, @Param("now") Instant now);

    /**
     * 查询 Run 是否处于取消请求中或已终止。
     */
    @Select("SELECT status FROM runs WHERE id = #{runId}")
    String selectStatusById(@Param("runId") String runId);

    /**
     * 仅在仍持有当前租约（worker_id + execution_epoch）且处于 running 状态时递增 LLM 请求计数。
     */
    @Update(
            "UPDATE runs SET llm_request_count = llm_request_count + 1, updated_at = #{now} "
                    + "WHERE id = #{runId} AND worker_id = #{workerId} "
                    + "AND execution_epoch = #{executionEpoch} AND status = 'running'")
    int incrementLlmRequestCountIfOwner(
            @Param("runId") String runId,
            @Param("workerId") String workerId,
            @Param("executionEpoch") long executionEpoch,
            @Param("now") Instant now);

    /**
     * 仅在仍持有当前租约时将 Run 置为 waiting_for_approval 并释放租约。
     */
    @Update(
            "UPDATE runs SET status = 'waiting_for_approval', worker_id = NULL, "
                    + "lease_expires_at = NULL, updated_at = #{now} "
                    + "WHERE id = #{runId} AND worker_id = #{workerId} "
                    + "AND execution_epoch = #{executionEpoch} AND status = 'running'")
    int markWaitingForApprovalIfOwner(
            @Param("runId") String runId,
            @Param("workerId") String workerId,
            @Param("executionEpoch") long executionEpoch,
            @Param("now") Instant now);

    /**
     * 仅在仍持有当前租约且处于 running 状态时将 Run 置为 completed 终态。
     */
    @Update(
            "UPDATE runs SET status = 'completed', report_message_id = #{reportMessageId}, "
                    + "usage = #{usage, typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                    + "worker_id = NULL, lease_expires_at = NULL, "
                    + "finished_at = #{now}, updated_at = #{now} "
                    + "WHERE id = #{runId} AND worker_id = #{workerId} "
                    + "AND execution_epoch = #{executionEpoch} AND status = 'running'")
    int markCompletedIfOwner(
            @Param("runId") String runId,
            @Param("workerId") String workerId,
            @Param("executionEpoch") long executionEpoch,
            @Param("reportMessageId") String reportMessageId,
            @Param("usage") java.util.Map<String, Object> usage,
            @Param("now") Instant now);

    /**
     * 仅在仍持有当前租约时将 Run 置为 cancelled 终态。
     */
    @Update(
            "UPDATE runs SET status = 'cancelled', worker_id = NULL, lease_expires_at = NULL, "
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
    @Update(
            "UPDATE runs SET status = 'failed', safe_error_code = #{safeErrorCode}, "
                    + "worker_id = NULL, lease_expires_at = NULL, "
                    + "finished_at = #{now}, updated_at = #{now} "
                    + "WHERE id = #{runId} AND worker_id = #{workerId} "
                    + "AND execution_epoch = #{executionEpoch} "
                    + "AND status IN ('running', 'cancelling')")
    int markFailedIfOwner(
            @Param("runId") String runId,
            @Param("workerId") String workerId,
            @Param("executionEpoch") long executionEpoch,
            @Param("safeErrorCode") String safeErrorCode,
            @Param("now") Instant now);
}
