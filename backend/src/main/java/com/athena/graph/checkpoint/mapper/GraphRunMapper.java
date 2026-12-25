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
                        + "    WHERE status = 'QUEUED' "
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
                        + "base_checkpoint_id = head_checkpoint_id, "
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
}
