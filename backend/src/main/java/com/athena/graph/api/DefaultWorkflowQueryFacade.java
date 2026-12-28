package com.athena.graph.api;

import com.athena.config.JacksonConfig;
import com.athena.graph.api.WorkflowCommandFacade.BranchLocator;
import com.athena.graph.api.WorkflowCommandFacade.WorkflowActor;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.timetravel.ThreadRunCommandService;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessagesResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.graph.timetravel.TimeTravelService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * {@link WorkflowQueryFacade} 的默认实现，聚合图运行、检查点、投影视图及分支查询能力。
 */
@Service
public class DefaultWorkflowQueryFacade implements WorkflowQueryFacade {

    private final GraphRunMapper graphRunMapper;
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final ConversationMessageViewMapper messageViewMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final TimeTravelService timeTravelService;
    private final ThreadRunCommandService threadRunCommandService;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();

    @Autowired
    public DefaultWorkflowQueryFacade(
            GraphRunMapper graphRunMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            RunStepMetricMapper stepMetricMapper,
            InterruptTicketMapper interruptTicketMapper,
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            TimeTravelService timeTravelService,
            ThreadRunCommandService threadRunCommandService) {
        this.graphRunMapper = graphRunMapper;
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.messageViewMapper = messageViewMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.timeTravelService = timeTravelService;
        this.threadRunCommandService = threadRunCommandService;
    }

    @Override
    public Optional<GraphRunEntity> findRun(String runId) {
        if (isBlank(runId)) {
            return Optional.empty();
        }
        return Optional.ofNullable(graphRunMapper.selectById(runId));
    }

    @Override
    public Optional<CheckpointEntity> findCheckpoint(CheckpointLocator locator) {
        if (locator == null || isBlank(locator.threadId()) || isBlank(locator.checkpointId())) {
            return Optional.empty();
        }
        String ns = locator.checkpointNs() == null ? "" : locator.checkpointNs();
        return Optional.ofNullable(checkpointMapper.selectByKey(locator.threadId(), ns, locator.checkpointId()));
    }

    @Override
    public List<CheckpointEntity> listCheckpointsByRunId(String runId) {
        if (isBlank(runId)) {
            return List.of();
        }
        List<CheckpointEntity> rows = checkpointMapper.listByRunId(runId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public Map<String, Object> loadCheckpointState(CheckpointLocator locator) {
        CheckpointEntity ck = findCheckpoint(locator).orElse(null);
        if (ck == null || ck.getChannelVersions() == null || ck.getChannelVersions().isEmpty()) {
            return Map.of();
        }
        List<BlobKey> keys = ck.getChannelVersions().entrySet().stream()
                .map(e -> new BlobKey(e.getKey(), e.getValue()))
                .toList();
        List<CheckpointBlobEntity> blobs = checkpointBlobMapper.selectByKeys(
                ck.getThreadId(), ck.getCheckpointNs(), keys);
        Map<String, Object> state = new LinkedHashMap<>();
        for (CheckpointBlobEntity blob : blobs) {
            if (blob.getPayloadBytes() == null) {
                continue;
            }
            try {
                state.put(blob.getChannelName(), objectMapper.readValue(blob.getPayloadBytes(), Object.class));
            } catch (IOException ignored) {
                // 历史或二进制编解码载荷无法按 JSON 解析时，仅保留 codec 元信息。
                state.put(blob.getChannelName(), Map.of("codec", blob.getCodec()));
            }
        }
        return state;
    }

    @Override
    public List<RunStepMetricEntity> listStepMetricsByRunId(String runId) {
        if (isBlank(runId)) {
            return List.of();
        }
        List<RunStepMetricEntity> rows = stepMetricMapper.listByRunId(runId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<RunStepMetricEntity> listReasoningRounds(String runId, int afterRound, int limit) {
        if (isBlank(runId)) {
            return List.of();
        }
        List<RunStepMetricEntity> rows = stepMetricMapper.listReasoningRounds(runId, afterRound, limit);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<InterruptTicketEntity> listInterruptTicketsByRunId(String runId) {
        if (isBlank(runId)) {
            return List.of();
        }
        List<InterruptTicketEntity> rows = interruptTicketMapper.selectByRunId(runId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<InterruptTicketEntity> listPendingInterruptTicketsByRunId(String runId) {
        if (isBlank(runId)) {
            return List.of();
        }
        List<InterruptTicketEntity> rows = interruptTicketMapper.selectPendingByRunId(runId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<ConversationMessageViewEntity> listMessagesBySession(String sessionId) {
        if (isBlank(sessionId)) {
            return List.of();
        }
        List<ConversationMessageViewEntity> rows = messageViewMapper.listBySessionOrdered(sessionId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<ToolCallAuditEntity> listToolAuditsBySession(String sessionId) {
        if (isBlank(sessionId)) {
            return List.of();
        }
        List<ToolCallAuditEntity> rows = toolCallAuditMapper.listBySessionOrdered(sessionId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<ToolCallAuditEntity> listToolAuditsByRunId(String runId) {
        if (isBlank(runId)) {
            return List.of();
        }
        List<ToolCallAuditEntity> rows = toolCallAuditMapper.listByRunId(runId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public BranchTreeResponse listBranchesByThread(String threadId, WorkflowActor actor) {
        return timeTravelService.listBranches(threadId, actor.actorId(), actor.superAdmin());
    }

    @Override
    public BranchTreeResponse listBranchesBySession(String sessionId, WorkflowActor actor) {
        return threadRunCommandService.listBranchesBySession(sessionId, actor.actorId(), actor.superAdmin());
    }

    @Override
    public BranchMessagesResponse listBranchMessages(BranchLocator branch, WorkflowActor actor) {
        return timeTravelService.listBranchMessages(
                branch.threadId(), branch.branchId(), actor.actorId(), actor.superAdmin());
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }
}
