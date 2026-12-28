package com.athena.graph.checkpoint.mapper;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface GraphRunMapper extends BaseMapper<GraphRunEntity> {

        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE graph_runs SET "
                        + "status = 'RUNNING', "
                        + "execution_epoch = execution_epoch + 1, "
                        + "worker_id = #{workerId}, "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "execution_deadline_at = COALESCE(execution_deadline_at, db_now.ts + make_interval(secs => #{executionSeconds})), "
                        + "started_at = COALESCE(started_at, db_now.ts), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE graph_runs.id = ("
                        + "    SELECT id FROM graph_runs "
                        + "    WHERE status = 'QUEUED' AND origin = 'user' "
                        + "    ORDER BY queued_at ASC, id ASC "
                        + "    FOR UPDATE SKIP LOCKED "
                        + "    LIMIT 1"
                        + ") "
                        + "RETURNING graph_runs.*")
        @ResultMap("mybatis-plus_GraphRunEntity")
        GraphRunEntity claimNextQueuedRun(
                        @Param("workerId") String workerId,
                        @Param("leaseSeconds") int leaseSeconds,
                        @Param("executionSeconds") int executionSeconds);

        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE graph_runs SET "
                        + "status = 'RUNNING', "
                        + "execution_epoch = execution_epoch + 1, "
                        + "worker_id = #{workerId}, "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "execution_deadline_at = COALESCE(execution_deadline_at, db_now.ts + make_interval(secs => #{executionSeconds})), "
                        + "started_at = COALESCE(started_at, db_now.ts), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE graph_runs.id = #{runId} AND graph_runs.status = 'QUEUED' "
                        + "RETURNING graph_runs.*")
        @ResultMap("mybatis-plus_GraphRunEntity")
        GraphRunEntity claimRunById(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("leaseSeconds") int leaseSeconds,
                        @Param("executionSeconds") int executionSeconds);

        @Select("WITH db_now AS (SELECT clock_timestamp() AS ts) "
                        + "UPDATE graph_runs SET "
                        + "lease_expires_at = db_now.ts + make_interval(secs => #{leaseSeconds}), "
                        + "updated_at = db_now.ts "
                        + "FROM db_now "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING') "
                        + "RETURNING status")
        GraphRunStatus renewLeaseAndGetStatus(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("leaseSeconds") int leaseSeconds);

        @Select("SELECT * FROM graph_runs WHERE id = #{runId} FOR UPDATE")
        @ResultMap("mybatis-plus_GraphRunEntity")
        GraphRunEntity selectByIdForUpdate(@Param("runId") String runId);

        @Select("SELECT id FROM graph_runs "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING') "
                        + "FOR UPDATE")
        String lockActiveLeaseOwner(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch);

        @Update("UPDATE graph_runs SET "
                        + "status = 'CANCELLING', "
                        + "cancel_requested_at = COALESCE(cancel_requested_at, #{now}), "
                        + "updated_at = #{now} "
                        + "WHERE id = #{runId} AND status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION')")
        int requestCancel(@Param("runId") String runId, @Param("now") Instant now);

        @Update("UPDATE graph_runs SET "
                        + "status = 'QUEUED', "
                        + "trigger_type = 'RESUME_INTERRUPT', "
                        + "trigger_payload = #{triggerPayload,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, "
                        + "start_checkpoint_id = head_checkpoint_id, "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "queued_at = #{now}, "
                        + "updated_at = #{now} "
                        + "WHERE id = #{runId} AND status = 'WAITING_FOR_INTERACTION'")
        int resumeWaitingRun(
                        @Param("runId") String runId,
                        @Param("triggerPayload") java.util.Map<String, Object> triggerPayload,
                        @Param("now") Instant now);

        @Update("UPDATE graph_runs SET "
                        + "status = 'QUEUED', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "queued_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status = 'RUNNING'")
        int releaseLeaseForRequeueFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch);

        @Update("UPDATE graph_runs SET "
                        + "status = 'QUEUED', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "queued_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE status = 'RUNNING' AND lease_expires_at < clock_timestamp() "
                        + "AND execution_epoch < max_attempts")
        int requeueLeaseExpiredRuns();

        @Select("UPDATE graph_runs SET "
                        + "status = 'FAILED', "
                        + "error_code = 'lease_attempts_exhausted', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE status = 'RUNNING' AND lease_expires_at < clock_timestamp() "
                        + "AND execution_epoch >= max_attempts "
                        + "RETURNING *")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> failExhaustedLeaseRuns();

        @Select("UPDATE graph_runs SET "
                        + "status = 'FAILED', "
                        + "error_code = 'execution_timeout', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE status IN ('RUNNING', 'CANCELLING') "
                        + "AND execution_deadline_at IS NOT NULL "
                        + "AND execution_deadline_at < clock_timestamp() "
                        + "RETURNING *")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> failDeadlineExceededRuns();

        @Select("UPDATE graph_runs SET "
                        + "status = 'CANCELLED', "
                        + "error_code = 'run_cancelled', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE status = 'CANCELLING' AND lease_expires_at < clock_timestamp() "
                        + "RETURNING *")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> reclaimCancellingRuns();

        @Update("UPDATE graph_runs SET head_checkpoint_id = #{checkpointId}, updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int updateHeadCheckpointFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("checkpointId") String checkpointId);

        @Update("UPDATE graph_runs SET "
                        + "status = 'WAITING_FOR_INTERACTION', "
                        + "head_checkpoint_id = #{checkpointId}, "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int markWaitingFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("checkpointId") String checkpointId);

        @Update("UPDATE graph_runs SET "
                        + "status = 'WAITING_FOR_INTERACTION', "
                        + "head_checkpoint_id = #{checkpointId}, "
                        + "usage = COALESCE(#{usage,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, usage), "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int markWaitingWithUsageFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("checkpointId") String checkpointId,
                        @Param("usage") java.util.Map<String, Object> usage);

        @Update("UPDATE graph_runs SET "
                        + "status = 'COMPLETED', "
                        + "head_checkpoint_id = COALESCE(#{checkpointId}, head_checkpoint_id), "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int markCompletedFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("checkpointId") String checkpointId);

        @Update("UPDATE graph_runs SET "
                        + "status = 'COMPLETED', "
                        + "head_checkpoint_id = COALESCE(#{checkpointId}, head_checkpoint_id), "
                        + "usage = COALESCE(#{usage,typeHandler=com.athena.config.typehandler.JsonbMapTypeHandler}, usage), "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int markCompletedWithUsageFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("checkpointId") String checkpointId,
                        @Param("usage") java.util.Map<String, Object> usage);

        @Select("<script>"
                        + "SELECT * FROM graph_runs "
                        + "WHERE session_id = #{sessionId} AND owner_id = #{ownerId} "
                        + "<if test='cursorCreatedAt != null and cursorId != null'>"
                        + "AND (created_at &lt; #{cursorCreatedAt} "
                        + "     OR (created_at = #{cursorCreatedAt} AND id &lt; #{cursorId})) "
                        + "</if>"
                        + "ORDER BY created_at DESC, id DESC "
                        + "LIMIT #{limitPlusOne}"
                        + "</script>")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> listBySessionCursor(
                        @Param("sessionId") String sessionId,
                        @Param("ownerId") String ownerId,
                        @Param("cursorCreatedAt") Instant cursorCreatedAt,
                        @Param("cursorId") String cursorId,
                        @Param("limitPlusOne") int limitPlusOne);

        /**
         * 按会话与分支游标分页查询 Run 的参数对象。
         */
        record SessionBranchRunCursorQuery(
                        String sessionId,
                        String ownerId,
                        String branchId,
                        @org.springframework.lang.Nullable Instant cursorCreatedAt,
                        @org.springframework.lang.Nullable String cursorId,
                        int limitPlusOne) {
        }

        @Select("<script>"
                        + "SELECT * FROM graph_runs "
                        + "WHERE session_id = #{query.sessionId} "
                        + "AND owner_id = #{query.ownerId} "
                        + "AND branch_id = #{query.branchId} "
                        + "<if test='query.cursorCreatedAt != null and query.cursorId != null'>"
                        + "AND (created_at &lt; #{query.cursorCreatedAt} "
                        + "     OR (created_at = #{query.cursorCreatedAt} AND id &lt; #{query.cursorId})) "
                        + "</if>"
                        + "ORDER BY created_at DESC, id DESC "
                        + "LIMIT #{query.limitPlusOne}"
                        + "</script>")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> listBySessionAndBranchCursor(
                        @Param("query") SessionBranchRunCursorQuery query);

        @Select("SELECT COUNT(*) FROM graph_runs "
                        + "WHERE session_id = #{sessionId} "
                        + "AND status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING')")
        long countActiveBySessionId(@Param("sessionId") String sessionId);

        @Select("SELECT * FROM graph_runs "
                        + "WHERE session_id = #{sessionId} AND status = 'WAITING_FOR_INTERACTION' "
                        + "ORDER BY created_at DESC LIMIT 1")
        @ResultMap("mybatis-plus_GraphRunEntity")
        GraphRunEntity selectLatestWaitingBySessionId(@Param("sessionId") String sessionId);

        @Update("UPDATE graph_runs SET "
                        + "status = 'FAILED', "
                        + "error_code = #{errorCode}, "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE origin = 'eval' AND eval_trial_id = #{trialId} "
                        + "AND status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING')")
        int terminateUnfinishedByEvalTrialId(
                        @Param("trialId") String trialId,
                        @Param("errorCode") String errorCode);

        @Update("UPDATE graph_runs SET "
                        + "status = 'CANCELLED', "
                        + "error_code = 'run_cancelled', "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int markCancelledFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch);

        @Update("UPDATE graph_runs SET "
                        + "status = 'FAILED', "
                        + "error_code = #{errorCode}, "
                        + "worker_id = NULL, "
                        + "lease_expires_at = NULL, "
                        + "finished_at = clock_timestamp(), "
                        + "updated_at = clock_timestamp() "
                        + "WHERE id = #{runId} AND worker_id = #{workerId} AND execution_epoch = #{epoch} "
                        + "AND status IN ('RUNNING', 'CANCELLING')")
        int markFailedFenced(
                        @Param("runId") String runId,
                        @Param("workerId") String workerId,
                        @Param("epoch") long epoch,
                        @Param("errorCode") String errorCode);

        @Select("SELECT * FROM graph_runs "
                        + "WHERE thread_id = #{threadId} AND branch_id = #{branchId} "
                        + "ORDER BY created_at DESC, id DESC")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> listByThreadAndBranch(
                        @Param("threadId") String threadId,
                        @Param("branchId") String branchId);

        @Select("SELECT COUNT(*) FROM graph_runs "
                        + "WHERE branch_id = #{branchId} "
                        + "AND status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING')")
        int countActiveByBranchId(@Param("branchId") String branchId);

        @Select("<script>"
                        + "SELECT gr.* FROM graph_runs gr "
                        + "LEFT JOIN graph_versions gv ON gv.id = gr.graph_version_id "
                        + "WHERE 1 = 1 "
                        + "<if test='graphId != null and graphId != \"\"'>"
                        + "AND gv.graph_id = #{graphId} "
                        + "</if>"
                        + "<if test='graphVersionId != null and graphVersionId != \"\"'>"
                        + "AND gr.graph_version_id = #{graphVersionId} "
                        + "</if>"
                        + "<if test='status != null and status != \"\"'>"
                        + "AND gr.status = #{status} "
                        + "</if>"
                        + "<if test='threadId != null and threadId != \"\"'>"
                        + "AND gr.thread_id = #{threadId} "
                        + "</if>"
                        + "ORDER BY gr.created_at DESC, gr.id DESC "
                        + "LIMIT #{limit} OFFSET #{offset}"
                        + "</script>")
        @ResultMap("mybatis-plus_GraphRunEntity")
        List<GraphRunEntity> listStudioRuns(
                        @Param("graphId") String graphId,
                        @Param("graphVersionId") String graphVersionId,
                        @Param("status") String status,
                        @Param("threadId") String threadId,
                        @Param("limit") int limit,
                        @Param("offset") int offset);
}
