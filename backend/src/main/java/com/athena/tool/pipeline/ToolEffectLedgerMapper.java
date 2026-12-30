package com.athena.tool.pipeline;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.List;

/** 工具副作用账本数据访问接口。 */
@Mapper
public interface ToolEffectLedgerMapper extends BaseMapper<ToolEffectLedgerEntity> {

    /** 标记工具执行结果的参数对象。 */
    record ExecutionResultUpdate(
            String key,
            long expectedExecutionEpoch,
            String status,
            @Nullable String resultRef,
            Instant updatedAt) {}

    /** 写入人工/系统对账结论的参数对象。 */
    record ResolveEntryCommand(
            String key,
            String status,
            @Nullable String resultRef,
            String action,
            @Nullable String resolvedBy,
            Instant resolvedAt,
            @Nullable String note) {}

    @Insert(
            "INSERT INTO tool_effect_ledger (idempotency_key, thread_id, run_id, checkpoint_ns, "
                    + "checkpoint_id, task_id, tool_call_seq, protocol_tool_call_id, tool_id, "
                    + "function_name, tool_kind, side_effect_level, arguments_json, "
                    + "proposed_arguments_json, arguments_sha256, execution_epoch, status, "
                    + "reconciliation_status, created_at, updated_at) VALUES ("
                    + "#{idempotencyKey}, #{threadId}, #{runId}, #{checkpointNs}, #{checkpointId}, "
                    + "#{taskId}, #{toolCallSeq}, #{protocolToolCallId,jdbcType=VARCHAR}, #{toolId}, "
                    + "#{functionName}, #{toolKind}, #{sideEffectLevel}, #{argumentsJson}, "
                    + "#{proposedArgumentsJson}, #{argumentsSha256}, "
                    + "#{executionEpoch,jdbcType=BIGINT}, #{status}, #{reconciliationStatus}, "
                    + "#{createdAt}, #{updatedAt}) ON CONFLICT (idempotency_key) DO NOTHING")
    int insertIfAbsent(ToolEffectLedgerEntity entry);

    @Update(
            "UPDATE tool_effect_ledger SET status = #{status}, result_ref = #{resultRef,jdbcType=VARCHAR}, "
                    + "updated_at = #{updatedAt}, "
                    + "reconciliation_status = CASE WHEN status = 'UNKNOWN' THEN 'RESOLVED' "
                    + "ELSE reconciliation_status END, "
                    + "reconciliation_action = CASE WHEN status = 'UNKNOWN' THEN 'SYSTEM' "
                    + "ELSE reconciliation_action END, "
                    + "resolved_at = CASE WHEN status = 'UNKNOWN' THEN #{updatedAt} ELSE resolved_at END "
                    + "WHERE idempotency_key = #{key} AND execution_epoch = #{expectedExecutionEpoch} "
                    + "AND status IN ('IN_FLIGHT', 'UNKNOWN') "
                    + "AND reconciliation_status <> 'RESOLVED'")
    int markExecutionResult(ExecutionResultUpdate command);

    @Update(
            "UPDATE tool_effect_ledger SET run_id = #{entry.runId}, "
                    + "checkpoint_ns = #{entry.checkpointNs}, "
                    + "checkpoint_id = #{entry.checkpointId}, task_id = #{entry.taskId}, "
                    + "tool_call_seq = #{entry.toolCallSeq}, "
                    + "protocol_tool_call_id = #{entry.protocolToolCallId,jdbcType=VARCHAR}, "
                    + "tool_id = #{entry.toolId}, function_name = #{entry.functionName}, "
                    + "tool_kind = #{entry.toolKind}, side_effect_level = #{entry.sideEffectLevel}, "
                    + "arguments_json = #{entry.argumentsJson}, "
                    + "proposed_arguments_json = #{entry.proposedArgumentsJson}, "
                    + "arguments_sha256 = #{entry.argumentsSha256}, "
                    + "execution_epoch = #{entry.executionEpoch,jdbcType=BIGINT}, "
                    + "status = 'IN_FLIGHT', "
                    + "result_ref = NULL, reconciliation_status = 'NONE', "
                    + "reconciliation_reason = NULL, reconciliation_action = NULL, "
                    + "resolved_by = NULL, resolved_at = NULL, resolution_note = NULL, "
                    + "updated_at = #{entry.updatedAt} WHERE idempotency_key = #{entry.idempotencyKey} "
                    + "AND execution_epoch = #{expectedExecutionEpoch} "
                    + "AND ((status = 'IN_FLIGHT' AND reconciliation_status = 'NONE') "
                    + "OR (status = 'UNKNOWN' AND reconciliation_status <> 'RESOLVED') "
                    + "OR (status = 'FAILED' AND (reconciliation_status = 'NONE' "
                    + "OR reconciliation_action = 'NOT_OCCURRED')))")
    int restartInFlight(
            @Param("entry") ToolEffectLedgerEntity entry,
            @Param("expectedExecutionEpoch") long expectedExecutionEpoch);

    @Update(
            "UPDATE tool_effect_ledger SET status = #{status}, result_ref = #{resultRef,jdbcType=VARCHAR}, "
                    + "updated_at = #{resolvedAt}, reconciliation_status = 'RESOLVED', "
                    + "reconciliation_action = #{action}, resolved_by = #{resolvedBy,jdbcType=VARCHAR}, "
                    + "resolved_at = #{resolvedAt}, resolution_note = #{note,jdbcType=VARCHAR} "
                    + "WHERE idempotency_key = #{key} AND status IN ('IN_FLIGHT', 'UNKNOWN') "
                    + "AND reconciliation_status <> 'RESOLVED'")
    int resolveEntry(ResolveEntryCommand command);

    @Update(
            "UPDATE tool_effect_ledger l SET status = 'UNKNOWN', "
                    + "reconciliation_status = 'PENDING', "
                    + "reconciliation_reason = CASE "
                    + "WHEN r.status = 'CANCELLED' THEN 'run_cancelled' "
                    + "WHEN r.status = 'COMPLETED' THEN 'run_completed' "
                    + "ELSE COALESCE(NULLIF(r.error_code, ''), 'run_failed') END, "
                    + "updated_at = #{now} FROM graph_runs r WHERE l.run_id = r.id "
                    + "AND l.status IN ('IN_FLIGHT', 'UNKNOWN') "
                    + "AND l.reconciliation_status = 'NONE' "
                    + "AND r.status IN ('FAILED', 'CANCELLED', 'COMPLETED')")
    int markTerminalRunEntriesUnknown(@Param("now") Instant now);

    @Select(
            "SELECT l.* FROM tool_effect_ledger l JOIN graph_runs r ON r.id = l.run_id "
                    + "WHERE r.owner_id = #{ownerId} AND l.reconciliation_status = 'PENDING' "
                    + "AND l.status = 'UNKNOWN' "
                    + "ORDER BY l.created_at ASC, l.idempotency_key ASC LIMIT #{limit}")
    @ResultMap("mybatis-plus_ToolEffectLedgerEntity")
    List<ToolEffectLedgerEntity> selectPendingByOwner(
            @Param("ownerId") String ownerId, @Param("limit") int limit);

    @Select("SELECT * FROM tool_effect_ledger WHERE idempotency_key = #{key} FOR UPDATE")
    @ResultMap("mybatis-plus_ToolEffectLedgerEntity")
    @Nullable
    ToolEffectLedgerEntity selectByIdForUpdate(@Param("key") String key);

    @Select("SELECT COUNT(*) FROM graph_runs WHERE id = #{runId} AND owner_id = #{ownerId}")
    int countOwnedRun(@Param("runId") String runId, @Param("ownerId") String ownerId);
}
