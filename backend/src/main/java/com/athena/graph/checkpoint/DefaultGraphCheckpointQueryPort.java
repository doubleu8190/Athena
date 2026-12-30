package com.athena.graph.checkpoint;

import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class DefaultGraphCheckpointQueryPort implements GraphCheckpointQueryPort {

    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();

    @Autowired
    public DefaultGraphCheckpointQueryPort(
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            RunStepMetricMapper stepMetricMapper,
            InterruptTicketMapper interruptTicketMapper) {
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.interruptTicketMapper = interruptTicketMapper;
    }

    @Override
    public Map<String, Object> loadCheckpointState(String threadId, String checkpointId) {
        if (threadId == null
                || threadId.isBlank()
                || checkpointId == null
                || checkpointId.isBlank()) {
            return Map.of();
        }
        CheckpointEntity ck = checkpointMapper.selectByKey(threadId, "", checkpointId);
        if (ck == null || ck.getChannelVersions() == null || ck.getChannelVersions().isEmpty()) {
            return Map.of();
        }
        List<BlobKey> keys =
                ck.getChannelVersions().entrySet().stream()
                        .map(e -> new BlobKey(e.getKey(), e.getValue()))
                        .toList();
        List<CheckpointBlobEntity> blobs = checkpointBlobMapper.selectByKeys(threadId, "", keys);
        Map<String, Object> state = new LinkedHashMap<>();
        for (CheckpointBlobEntity blob : blobs) {
            if (blob.getPayloadBytes() == null) {
                continue;
            }
            try {
                state.put(
                        blob.getChannelName(),
                        objectMapper.readValue(blob.getPayloadBytes(), Object.class));
            } catch (IOException ignored) {
                state.put(blob.getChannelName(), Map.of("codec", blob.getCodec()));
            }
        }
        return state;
    }

    @Override
    public List<CheckpointRecord> listCheckpointsByRunId(String runId) {
        return checkpointMapper.listByRunId(runId).stream()
                .map(ck ->
                        new CheckpointRecord(
                                ck.getCheckpointId(),
                                ck.getParentCheckpointId(),
                                ck.getCheckpointNs(),
                                ck.getSuperstep(),
                                ck.getStatus() == null ? null : ck.getStatus().value(),
                                ck.getGraphVersionId()))
                .toList();
    }

    @Override
    public List<StepMetricRecord> listStepMetricsByRunId(String runId) {
        List<RunStepMetricEntity> entities = stepMetricMapper.listByRunId(runId);
        return entities.stream()
                .map(sm ->
                        new StepMetricRecord(
                                sm.getNodeId(),
                                sm.getCheckpointNs(),
                                sm.getSuperstep(),
                                sm.getDurationMs(),
                                sm.getInputTokens(),
                                sm.getCachedInputTokens(),
                                sm.getOutputTokens(),
                                sm.getErrorCode()))
                .toList();
    }

    @Override
    public List<InterruptTicketRecord> listInterruptTicketsByRunId(String runId) {
        List<InterruptTicketEntity> entities = interruptTicketMapper.selectByRunId(runId);
        return entities.stream()
                .map(it ->
                        new InterruptTicketRecord(
                                it.getId(),
                                it.getInterruptType() == null ? null : it.getInterruptType().name(),
                                it.getStatus() == null ? null : it.getStatus().name(),
                                it.getDecision() != null
                                                && it.getDecision().get("approved_by")
                                                        instanceof String s
                                        ? s
                                        : null))
                .toList();
    }
}
