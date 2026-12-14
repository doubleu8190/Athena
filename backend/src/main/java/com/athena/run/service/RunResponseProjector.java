package com.athena.run.service;

import com.athena.mcp.entity.McpToolEntity;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Run 响应与工具调用详情投影辅助器：聚合待补充输入、待审批卡片、子智能体投影及 MCP 白名单结果。
 */
final class RunResponseProjector {

        private final RunInputRequestMapper runInputRequestMapper;
        private final RunToolCallMapper runToolCallMapper;
        private final ToolCallProjectionHelper toolCallProjectionHelper;
        private final SubagentProjectionService subagentProjectionService;
        private final RunSnapshotService runSnapshotService;

        RunResponseProjector(
                        RunInputRequestMapper runInputRequestMapper,
                        RunToolCallMapper runToolCallMapper,
                        ToolCallProjectionHelper toolCallProjectionHelper,
                        SubagentProjectionService subagentProjectionService,
                        RunSnapshotService runSnapshotService) {
                this.runInputRequestMapper = runInputRequestMapper;
                this.runToolCallMapper = runToolCallMapper;
                this.toolCallProjectionHelper = toolCallProjectionHelper;
                this.subagentProjectionService = subagentProjectionService;
                this.runSnapshotService = runSnapshotService;
        }

        RunResponse toRunResponse(RunEntity run, boolean replayed) {
                if (run != null && run.getModelSnapshot() == null) {
                        runSnapshotService.hydrate(run);
                }
                RunInputRequestEntity pendingInput = runInputRequestMapper.selectPendingByRunId(run.getId());
                List<RunToolCallEntity> pendingApprovals = run.getStatus() == RunStatus.WAITING_FOR_APPROVAL
                                ? runToolCallMapper.selectPendingApprovals(run.getId())
                                : List.of();
                List<RunPendingToolApprovalResponse> projected = pendingApprovals.stream()
                                .map(call -> projectPendingApproval(run, call))
                                .toList();
                SubagentProjectionBundle subagentBundle = subagentProjectionService.projectForParentRun(run);
                List<RunInputInteractionResponse> inputInteractions = subagentProjectionService
                                .projectInputInteractions(run.getId());
                return RunResponse.fromEntityProjected(
                                run,
                                pendingInput,
                                projected,
                                subagentBundle.subagentTasks(),
                                subagentBundle.pendingSubagentInputs(),
                                subagentBundle.pendingSubagentApprovals(),
                                inputInteractions,
                                replayed);
        }

        /**
         * 通过 ToolApprovalFormatter 为待审批工具调用投影中文展示名称、摘要与可读参数。
         */
        RunPendingToolApprovalResponse projectPendingApproval(RunEntity run, RunToolCallEntity call) {
                ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(
                                run, call, toolCallProjectionHelper.loadMcpToolMeta(call));
                return RunPendingToolApprovalResponse.fromEntity(call, card);
        }

        /**
         * 构建单条工具调用详情响应，为 MCP 工具补充白名单参数与结果投影。
         */
        RunToolCallDetailResponse projectToolCallDetail(RunEntity run, RunToolCallEntity call) {
                McpToolEntity mcpTool = toolCallProjectionHelper.loadMcpToolMeta(call);
                ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(run, call, mcpTool);
                List<Map<String, Object>> formattedArgs = ToolModels.toFormattedArgumentMaps(card.formattedArguments());

                Map<String, Object> enrichedOutcome = call.getOutcome();
                if (mcpTool != null && enrichedOutcome != null) {
                        List<Map<String, Object>> formattedResults = toolCallProjectionHelper
                                        .projectWhitelistedResults(enrichedOutcome, mcpTool);
                        Map<String, Object> copy = new LinkedHashMap<>(enrichedOutcome);
                        copy.put("formatted_results", formattedResults);
                        enrichedOutcome = copy;
                }

                return RunToolCallDetailResponse.fromEntityProjected(
                                call, card, formattedArgs, enrichedOutcome);
        }
}
