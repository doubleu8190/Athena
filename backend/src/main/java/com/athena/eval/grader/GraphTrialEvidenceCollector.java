package com.athena.eval.grader;

import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class GraphTrialEvidenceCollector {

    private final ConversationMessageViewMapper messageViewMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();

    @Autowired
    public GraphTrialEvidenceCollector(
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            RunStepMetricMapper stepMetricMapper,
            InterruptTicketMapper interruptTicketMapper) {
        this.messageViewMapper = messageViewMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.interruptTicketMapper = interruptTicketMapper;
    }

    public TrialEvidence collect(
            EvalTrialEntity trial,
            EvalRunEntity evalRun,
            EvalVersionCaseEntity versionCase) {
        String sessionId = trial.getSessionId();
        List<String> runIds = trial.getRunIds() == null ? List.of() : trial.getRunIds();
        List<ConversationMessageViewEntity> messages = sessionId == null
                ? List.of()
                : messageViewMapper.listBySessionOrdered(sessionId);
        List<ToolCallAuditEntity> toolCalls = collectToolCalls(sessionId, runIds);
        RunArtifacts artifacts = collectRunArtifacts(runIds);
        VisitedStats stats = computeVisitedStats(trial, artifacts.metrics());

        Map<String, Object> finalState = loadFinalChannelState(trial, artifacts.checkpoints());
        String finalReply = extractLastAssistantReply(messages, finalState);
        EvalCasePayload payload = versionCase != null && versionCase.getPayload() != null
                ? versionCase.getPayload()
                : EvalCasePayload.EMPTY;
        int superstepCount = trial.getSuperstepCount() != null && trial.getSuperstepCount() > 0
                ? trial.getSuperstepCount()
                : artifacts.checkpoints().size();

        GraphTrialEvidence graphEvidence = new GraphTrialEvidence(
                artifacts.checkpoints(),
                artifacts.metrics(),
                artifacts.interrupts(),
                finalState,
                superstepCount,
                stats.visitedNodes(),
                stats.visitedSubgraphs(),
                stats.cachedInputTokens(),
                trial.getTotalCostUsd() == null ? BigDecimal.ZERO : trial.getTotalCostUsd());

        return new TrialEvidence(
                trial.getId(),
                extractUserTurns(payload),
                finalReply,
                toolCalls,
                trial.getLatencyMs() == null ? 0L : trial.getLatencyMs(),
                trial.getInputTokens() == null ? 0 : trial.getInputTokens(),
                trial.getOutputTokens() == null ? 0 : trial.getOutputTokens(),
                payload,
                evalRun == null ? null : evalRun.getJudgeConfig(),
                null,
                graphEvidence);
    }

    private record RunArtifacts(
            List<CheckpointEntity> checkpoints,
            List<RunStepMetricEntity> metrics,
            List<InterruptTicketEntity> interrupts) {
    }

    private record VisitedStats(
            List<String> visitedNodes,
            List<String> visitedSubgraphs,
            int cachedInputTokens) {
    }

    private RunArtifacts collectRunArtifacts(List<String> runIds) {
        List<CheckpointEntity> checkpoints = new ArrayList<>();
        List<RunStepMetricEntity> metrics = new ArrayList<>();
        List<InterruptTicketEntity> interrupts = new ArrayList<>();
        for (String runId : runIds) {
            if (runId == null || runId.isBlank()) {
                continue;
            }
            checkpoints.addAll(checkpointMapper.listByRunId(runId));
            metrics.addAll(stepMetricMapper.listByRunId(runId));
            interrupts.addAll(interruptTicketMapper.selectByRunId(runId));
        }
        return new RunArtifacts(checkpoints, metrics, interrupts);
    }

    private static VisitedStats computeVisitedStats(EvalTrialEntity trial, List<RunStepMetricEntity> metrics) {
        Set<String> visitedNodes = new LinkedHashSet<>();
        if (trial.getVisitedNodes() != null) {
            visitedNodes.addAll(trial.getVisitedNodes());
        }
        Set<String> visitedSubgraphs = new LinkedHashSet<>();
        if (trial.getVisitedSubgraphs() != null) {
            visitedSubgraphs.addAll(trial.getVisitedSubgraphs());
        }
        int cachedInputTokens = 0;
        for (RunStepMetricEntity m : metrics) {
            if (m.getNodeId() != null && !m.getNodeId().isBlank()) {
                visitedNodes.add(m.getNodeId());
            }
            if (m.getCheckpointNs() != null && !m.getCheckpointNs().isBlank()) {
                visitedSubgraphs.add(m.getCheckpointNs());
            }
            if (m.getCachedInputTokens() != null) {
                cachedInputTokens += m.getCachedInputTokens();
            }
        }
        return new VisitedStats(new ArrayList<>(visitedNodes), new ArrayList<>(visitedSubgraphs), cachedInputTokens);
    }

    private static List<String> extractUserTurns(EvalCasePayload payload) {
        return payload.turns().stream()
                .filter(t -> t != null && !t.isInputAnswer() && t.content() != null)
                .map(EvalTurn::content)
                .toList();
    }

    private List<ToolCallAuditEntity> collectToolCalls(String sessionId, List<String> runIds) {
        if (sessionId != null) {
            List<ToolCallAuditEntity> bySession = toolCallAuditMapper.listBySessionOrdered(sessionId);
            if (bySession != null && !bySession.isEmpty()) {
                return bySession;
            }
        }
        List<ToolCallAuditEntity> byRun = new ArrayList<>();
        for (String runId : runIds) {
            if (runId != null && !runId.isBlank()) {
                byRun.addAll(toolCallAuditMapper.listByRunId(runId));
            }
        }
        return byRun;
    }

    private Map<String, Object> loadFinalChannelState(
            EvalTrialEntity trial, List<CheckpointEntity> checkpoints) {
        CheckpointEntity head = null;
        String headId = trial.getHeadCheckpointId();
        if (headId != null && trial.getThreadId() != null) {
            head = checkpointMapper.selectByKey(trial.getThreadId(), "", headId);
        }
        if (head == null && !checkpoints.isEmpty()) {
            for (int i = checkpoints.size() - 1; i >= 0; i--) {
                CheckpointEntity c = checkpoints.get(i);
                if (c.getCheckpointNs() == null || c.getCheckpointNs().isEmpty()) {
                    head = c;
                    break;
                }
            }
            if (head == null) {
                head = checkpoints.getLast();
            }
        }
        if (head == null || head.getChannelVersions() == null || head.getChannelVersions().isEmpty()) {
            return Map.of();
        }
        List<BlobKey> keys = head.getChannelVersions().entrySet().stream()
                .map(e -> new BlobKey(e.getKey(), e.getValue()))
                .toList();
        List<CheckpointBlobEntity> blobs = checkpointBlobMapper.selectByKeys(
                head.getThreadId(), head.getCheckpointNs(), keys);
        Map<String, Object> state = new LinkedHashMap<>();
        for (CheckpointBlobEntity blob : blobs) {
            if (blob.getPayloadBytes() == null) {
                continue;
            }
            try {
                state.put(blob.getChannelName(), objectMapper.readValue(blob.getPayloadBytes(), Object.class));
            } catch (IOException ignored) {
                state.put(blob.getChannelName(), Map.of("codec", blob.getCodec()));
            }
        }
        return state;
    }

    private static String extractLastAssistantReply(
            List<ConversationMessageViewEntity> messages, Map<String, Object> finalState) {
        if (messages != null) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                ConversationMessageViewEntity msg = messages.get(i);
                if (msg != null && "assistant".equalsIgnoreCase(msg.getRole()) && msg.getParts() != null) {
                    StringBuilder sb = new StringBuilder();
                    for (Map<String, Object> part : msg.getParts()) {
                        if (part != null && "text".equals(String.valueOf(part.get("type")))) {
                            Object text = part.get("text");
                            if (text != null) {
                                sb.append(text);
                            }
                        }
                    }
                    if (!sb.isEmpty()) {
                        return sb.toString();
                    }
                }
            }
        }
        Object replyVal = finalState.get("final_reply");
        if (replyVal == null) {
            replyVal = finalState.get("output");
        }
        if (replyVal == null) {
            replyVal = finalState.get("answer");
        }
        return replyVal == null ? "" : String.valueOf(replyVal);
    }
}
