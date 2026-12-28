package com.athena.graph.api;

import com.athena.graph.api.WorkflowCommandFacade.BranchLocator;
import com.athena.graph.api.WorkflowCommandFacade.WorkflowActor;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessagesResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.lang.Nullable;

/**
 * 工作流只读查询门面接口，统一收敛运行、检查点、步骤指标、审批工单、消息视图、工具审计与分支查询。
 */
public interface WorkflowQueryFacade {

    /**
     * 检查点定位坐标。
     *
     * @param threadId     线程标识。
     * @param checkpointNs 检查点命名空间，可为空（默认根命名空间）。
     * @param checkpointId 检查点标识。
     */
    record CheckpointLocator(String threadId, @Nullable String checkpointNs, String checkpointId) {
    }

    /**
     * 按运行标识查询图运行记录。
     */
    Optional<GraphRunEntity> findRun(String runId);

    /**
     * 按复合定位坐标查询单个检查点。
     */
    Optional<CheckpointEntity> findCheckpoint(CheckpointLocator locator);

    /**
     * 列出指定运行关联的全部检查点。
     */
    List<CheckpointEntity> listCheckpointsByRunId(String runId);

    /**
     * 加载指定检查点的通道状态快照。
     */
    Map<String, Object> loadCheckpointState(CheckpointLocator locator);

    /**
     * 列出指定运行的节点步骤指标。
     */
    List<RunStepMetricEntity> listStepMetricsByRunId(String runId);

    /**
     * 按轮次游标分页查询指定运行的推理步骤指标。
     */
    List<RunStepMetricEntity> listReasoningRounds(String runId, int afterRound, int limit);

    /**
     * 列出指定运行的全部中断审批工单。
     */
    List<InterruptTicketEntity> listInterruptTicketsByRunId(String runId);

    /**
     * 列出指定运行当前待处理的中断审批工单。
     */
    List<InterruptTicketEntity> listPendingInterruptTicketsByRunId(String runId);

    /**
     * 按顺序查询指定会话的投影消息列表。
     */
    List<ConversationMessageViewEntity> listMessagesBySession(String sessionId);

    /**
     * 按顺序查询指定会话的工具调用审计记录。
     */
    List<ToolCallAuditEntity> listToolAuditsBySession(String sessionId);

    /**
     * 查询指定运行的工具调用审计记录。
     */
    List<ToolCallAuditEntity> listToolAuditsByRunId(String runId);

    /**
     * 查询指定线程下的分支树。
     */
    BranchTreeResponse listBranchesByThread(String threadId, WorkflowActor actor);

    /**
     * 查询指定会话下的分支树。
     */
    BranchTreeResponse listBranchesBySession(String sessionId, WorkflowActor actor);

    /**
     * 查询指定分支的消息列表及其兄弟分支信息。
     */
    BranchMessagesResponse listBranchMessages(BranchLocator branch, WorkflowActor actor);
}
