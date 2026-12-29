package com.athena.graph.checkpoint;

import com.athena.common.Hashes;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.CheckpointWriteMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.EscalationPolicy;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.InterruptRoutingPolicy;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.checkpoint.model.ResolvedInterruptRoute;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.projection.CqrsProjectionHook;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.StreamMode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class LeasedCheckpointStore implements Checkpointer {

    private final GraphRunMapper graphRunMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final CheckpointWriteMapper checkpointWriteMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final TransactionTemplate transactionTemplate;
    private final StateCodecRegistry codecRegistry;
    private final List<CheckpointCommitListener> commitListeners;
    private final ThreadMapper threadMapper;
    private final InterruptRoutingPort routingResolver;

    @Autowired
    public LeasedCheckpointStore(
            GraphRunMapper graphRunMapper,
            ThreadBranchMapper threadBranchMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            CheckpointWriteMapper checkpointWriteMapper,
            InterruptTicketMapper interruptTicketMapper,
            TransactionTemplate transactionTemplate,
            StateCodecRegistry codecRegistry,
            List<CheckpointCommitListener> commitListeners,
            ThreadMapper threadMapper,
            InterruptRoutingPort routingResolver) {
        this.graphRunMapper = graphRunMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.checkpointWriteMapper = checkpointWriteMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.transactionTemplate = transactionTemplate;
        this.codecRegistry = codecRegistry != null ? codecRegistry : new StateCodecRegistry();
        this.commitListeners = commitListeners == null ? List.of() : List.copyOf(commitListeners);
        this.threadMapper = threadMapper;
        this.routingResolver = routingResolver;
    }

    public LeasedCheckpointStore(
            GraphRunMapper graphRunMapper,
            ThreadBranchMapper threadBranchMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            CheckpointWriteMapper checkpointWriteMapper,
            InterruptTicketMapper interruptTicketMapper,
            TransactionTemplate transactionTemplate,
            StateCodecRegistry codecRegistry,
            CqrsProjectionHook projectionHook,
            ThreadMapper threadMapper,
            InterruptRoutingPort routingResolver) {
        this(
                graphRunMapper,
                threadBranchMapper,
                checkpointMapper,
                checkpointBlobMapper,
                checkpointWriteMapper,
                interruptTicketMapper,
                transactionTemplate,
                codecRegistry,
                toListeners(projectionHook),
                threadMapper,
                routingResolver);
    }

    private static List<CheckpointCommitListener> toListeners(CqrsProjectionHook hook) {
        if (hook == null) {
            return List.of();
        }
        return List.of(
                new CheckpointCommitListener() {
                    @Override
                    public void onSuperstepCommitted(
                            ExecutionIdentity identity, SuperstepCommitRequest request) {
                        hook.projectSuperstep(identity, request);
                    }

                    @Override
                    public void onInterruptCommitted(
                            ExecutionIdentity identity, InterruptCommitRequest request) {
                        hook.projectInterrupt(identity, request);
                    }
                });
    }

    @Override
    public void appendWrites(List<TaskWriteRecord> writes) {
        if (writes == null || writes.isEmpty()) {
            return;
        }
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.requireCurrent();
        transactionTemplate.executeWithoutResult(status -> {
            verifyLeaseOwnerOrThrow(ctx);
            Instant now = Instant.now();
            for (TaskWriteRecord record : writes) {
                CheckpointWriteEntity entity = new CheckpointWriteEntity();
                entity.setThreadId(record.threadId());
                entity.setCheckpointNs(record.checkpointNs());
                entity.setCheckpointId(record.targetCheckpointId());
                entity.setRunId(record.runId());
                entity.setSuperstep(record.superstep());
                entity.setTaskId(record.taskId());
                entity.setWriteIdx(record.writeIdx());
                entity.setWriteKind(record.writeKind());
                entity.setChannelName(record.channelName());
                entity.setValue(record.value() == null ? Map.of() : record.value());
                entity.setTaskPath(record.taskPath() == null ? "" : record.taskPath());
                entity.setCreatedAt(now);
                checkpointWriteMapper.insertIgnoreConflict(entity);
            }
        });
    }

    @Override
    public void commitSuperstep(CompiledGraph graph, SuperstepCommitRequest request) {
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.requireCurrent();
        transactionTemplate.executeWithoutResult(status -> {
            verifyLeaseOwnerOrThrow(ctx);
            Map<String, Long> effectiveVersions =
                    persistChangedBlobs(
                            graph,
                            request.threadId(),
                            request.checkpointNs(),
                            request.channelValues(),
                            request.changedChannels(),
                            request.channelVersions());

            insertCheckpointRow(
                    CheckpointRowSpec.forSuperstep(
                            request, ctx.identity().runId(), effectiveVersions));
            for (CheckpointCommitListener listener : commitListeners) {
                listener.onSuperstepCommitted(ctx.identity(), request);
            }

            if (GraphConstants.ROOT_NAMESPACE.equals(request.checkpointNs())) {
                graphRunMapper.updateHeadCheckpointFenced(
                        ctx.identity().runId(),
                        ctx.identity().workerId(),
                        ctx.identity().executionEpoch(),
                        request.checkpointId());
                threadBranchMapper.updateHeadCheckpoint(
                        request.threadId(), request.branchId(), request.checkpointId());
            }
        });
    }

    @Override
    public void commitInterrupt(CompiledGraph graph, InterruptCommitRequest request) {
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.requireCurrent();
        transactionTemplate.executeWithoutResult(status -> {
            verifyLeaseOwnerOrThrow(ctx);
            Map<String, Long> effectiveVersions =
                    persistChangedBlobs(
                            graph,
                            request.threadId(),
                            request.checkpointNs(),
                            request.channelValues(),
                            request.changedChannels(),
                            request.channelVersions());

            insertCheckpointRow(
                    CheckpointRowSpec.forInterrupt(
                            request, ctx.identity().runId(), effectiveVersions));
            for (CheckpointCommitListener listener : commitListeners) {
                listener.onInterruptCommitted(ctx.identity(), request);
            }

            if (!GraphConstants.ROOT_NAMESPACE.equals(request.checkpointNs())) {
                return;
            }

            Instant now = Instant.now();
            for (BubbledInterrupt interrupt : request.interrupts()) {
                insertInterruptTicket(request.threadId(), ctx.identity().runId(), interrupt, now);
            }
            graphRunMapper.markWaitingFenced(
                    ctx.identity().runId(),
                    ctx.identity().workerId(),
                    ctx.identity().executionEpoch(),
                    request.checkpointId());
            threadBranchMapper.updateHeadCheckpoint(
                    request.threadId(), request.branchId(), request.checkpointId());
        });
    }

    @Override
    public Optional<LoadedCheckpoint> loadCheckpoint(
            CompiledGraph graph, String threadId, String checkpointNs, String checkpointId) {
        if (checkpointId == null || checkpointId.isBlank()) {
            return Optional.empty();
        }
        CheckpointEntity entity =
                checkpointMapper.selectByKey(threadId, checkpointNs, checkpointId);
        return entity == null ? Optional.empty() : Optional.of(hydrateCheckpoint(graph, entity));
    }

    @Override
    public Optional<LoadedCheckpoint> loadLatestCheckpoint(
            CompiledGraph graph, String threadId, String checkpointNs) {
        CheckpointEntity entity =
                checkpointMapper.selectLatestByThreadAndNs(threadId, checkpointNs);
        return entity == null ? Optional.empty() : Optional.of(hydrateCheckpoint(graph, entity));
    }

    @Override
    public List<CheckpointWriteEntity> loadWrites(
            String threadId, String checkpointNs, String targetCheckpointId) {
        List<CheckpointWriteEntity> rows =
                checkpointWriteMapper.selectByTargetCheckpoint(
                        threadId, checkpointNs, targetCheckpointId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<CheckpointWriteEntity> loadWritesByRunAndSuperstep(
            String runId, String checkpointNs, int superstep) {
        List<CheckpointWriteEntity> rows =
                checkpointWriteMapper.selectByRunNsAndSuperstep(runId, checkpointNs, superstep);
        return rows == null ? List.of() : rows;
    }

    private void verifyLeaseOwnerOrThrow(ExecutionRuntimeContext ctx) {
        String locked =
                graphRunMapper.lockActiveLeaseOwner(
                        ctx.identity().runId(),
                        ctx.identity().workerId(),
                        ctx.identity().executionEpoch());
        if (locked == null) {
            throw new GraphLeaseLostException(
                    ctx.identity().runId(),
                    ctx.identity().workerId(),
                    ctx.identity().executionEpoch());
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Long> persistChangedBlobs(
            CompiledGraph graph,
            String threadId,
            String checkpointNs,
            Map<String, Object> channelValues,
            Set<String> changedChannels,
            Map<String, Long> channelVersions) {
        Map<String, Long> versions = new LinkedHashMap<>(channelVersions);
        if (changedChannels == null || changedChannels.isEmpty()) {
            return versions;
        }
        Instant now = Instant.now();
        for (String channelName : changedChannels) {
            Channel<Object, Object> channel =
                    (Channel<Object, Object>) graph.channels().get(channelName);
            if (channel == null || channel.isEphemeral()) {
                continue;
            }
            Object value = channelValues.get(channelName);
            byte[] encoded = codecRegistry.encode(channel, value);
            long blobVersion = checkpointBlobMapper.nextBlobVersion();

            CheckpointBlobEntity blob = new CheckpointBlobEntity();
            blob.setThreadId(threadId);
            blob.setCheckpointNs(checkpointNs);
            blob.setChannelName(channelName);
            blob.setVersion(blobVersion);
            blob.setCodec(channel.codecId());
            blob.setSchemaVersion(channel.schemaVersion());
            blob.setPayloadSha256(Hashes.sha256Hex(encoded));
            blob.setByteSize((long) encoded.length);
            blob.setPayloadBytes(encoded);
            blob.setCreatedAt(now);
            checkpointBlobMapper.insert(blob);
            versions.put(channelName, blobVersion);
        }
        return versions;
    }

    private void insertCheckpointRow(CheckpointRowSpec spec) {
        CheckpointEntity row = new CheckpointEntity();
        row.setThreadId(spec.threadId());
        row.setCheckpointNs(spec.checkpointNs());
        row.setCheckpointId(spec.checkpointId());
        row.setParentCheckpointId(spec.parentCheckpointId());
        row.setGraphVersionId(spec.graphVersionId());
        row.setRunId(spec.runId());
        row.setSuperstep(spec.superstep());
        row.setStatus(spec.status());
        row.setChannelVersions(spec.channelVersions());
        row.setVersionsSeen(spec.versionsSeen() == null ? Map.of() : spec.versionsSeen());
        row.setNextFrontier(
                spec.nextFrontier() == null ? NextFrontier.empty() : spec.nextFrontier());
        row.setMetadata(spec.metadata() == null ? Map.of() : spec.metadata());
        row.setCreatedAt(Instant.now());
        checkpointMapper.insert(row);
    }

    private record CheckpointRowSpec(
            String threadId,
            String checkpointNs,
            String checkpointId,
            String parentCheckpointId,
            String graphVersionId,
            String runId,
            int superstep,
            CheckpointStatus status,
            Map<String, Long> channelVersions,
            Map<String, Map<String, Long>> versionsSeen,
            NextFrontier nextFrontier,
            Map<String, Object> metadata) {

        static CheckpointRowSpec forSuperstep(
                SuperstepCommitRequest request, String runId, Map<String, Long> effectiveVersions) {
            return new CheckpointRowSpec(
                    request.threadId(),
                    request.checkpointNs(),
                    request.checkpointId(),
                    request.parentCheckpointId(),
                    request.graphVersionId(),
                    runId,
                    request.superstep(),
                    CheckpointStatus.COMMITTED,
                    effectiveVersions,
                    request.versionsSeen(),
                    request.nextFrontier(),
                    request.metadata());
        }

        static CheckpointRowSpec forInterrupt(
                InterruptCommitRequest request, String runId, Map<String, Long> effectiveVersions) {
            return new CheckpointRowSpec(
                    request.threadId(),
                    request.checkpointNs(),
                    request.checkpointId(),
                    request.parentCheckpointId(),
                    request.graphVersionId(),
                    runId,
                    request.superstep(),
                    CheckpointStatus.INTERRUPTED,
                    effectiveVersions,
                    request.versionsSeen(),
                    request.nextFrontier(),
                    request.metadata());
        }
    }

    private void insertInterruptTicket(
            String threadId, String runId, BubbledInterrupt interrupt, Instant now) {
        String initiatorId = resolveInitiatorId(threadId);
        ResolvedInterruptRoute route = routingResolver.resolve(initiatorId, interrupt.spec());

        InterruptTicketEntity ticket = new InterruptTicketEntity();
        ticket.setId(interrupt.spec().interruptId());
        ticket.setThreadId(threadId);
        ticket.setRunId(runId);
        ticket.setCheckpointNs(interrupt.checkpointNs());
        ticket.setCheckpointId(interrupt.checkpointId());
        ticket.setTaskId(interrupt.taskId());
        ticket.setInitiatorId(initiatorId);
        ticket.setInterruptType(interrupt.spec().type());
        ticket.setRoutingPolicy(InterruptRoutingPolicy.fromMap(interrupt.spec().routingPolicy()));
        ticket.setAssignedActorIds(route.assignedActorIds());
        ticket.setAssignedRoleIds(route.assignedRoleIds());
        ticket.setApprovalMode(route.approvalMode());
        ticket.setRequiredActorIds(route.requiredActorIds());
        ticket.setTimeoutAction(route.timeoutAction());
        ticket.setEscalationPolicy(EscalationPolicy.fromMap(route.escalationPolicy()));
        ticket.setSummaryForInitiator(route.summaryForInitiator());
        ticket.setPayload(interrupt.spec().payload());
        ticket.setEditableSchema(interrupt.spec().editableSchema());
        ticket.setStatus(InterruptTicketStatus.PENDING);
        ticket.setExpiresAt(route.expiresAt());
        ticket.setCreatedAt(now);
        ticket.setUpdatedAt(now);
        interruptTicketMapper.insert(ticket);

        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.currentOptional().orElse(null);
        if (ctx != null) {
            Map<String, Object> framePayload = new LinkedHashMap<>();
            framePayload.put("ticket_id", ticket.getId());
            framePayload.put("interrupt_type", ticket.getInterruptType().value());
            framePayload.put(
                    "summary_for_initiator",
                    ticket.getSummaryForInitiator() == null ? "" : ticket.getSummaryForInitiator());
            framePayload.put(
                    "editable_schema",
                    ticket.getEditableSchema() == null ? Map.of() : ticket.getEditableSchema());
            framePayload.put("assigned_actor_ids", ticket.getAssignedActorIds());
            framePayload.put("assigned_role_ids", ticket.getAssignedRoleIds());
            if (ticket.getExpiresAt() != null) {
                framePayload.put("expires_at", ticket.getExpiresAt().toString());
            }
            Runnable emitAction =
                    () ->
                            ctx.observability()
                                    .streamSink()
                                    .emit(
                                            StreamMode.UPDATES,
                                            "interrupt_created",
                                            interrupt.checkpointNs(),
                                            0,
                                            "interrupt",
                                            framePayload);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                emitAction.run();
                            }
                        });
            } else {
                emitAction.run();
            }
        }
    }

    private String resolveInitiatorId(String threadId) {
        ThreadEntity thread = threadMapper.selectById(threadId);
        if (thread != null && thread.getOwnerId() != null && !thread.getOwnerId().isBlank()) {
            return thread.getOwnerId();
        }
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.currentOptional().orElse(null);
        if (ctx != null
                && ctx.security().storeAccessContext() != null
                && ctx.security().storeAccessContext().actorId() != null) {
            return ctx.security().storeAccessContext().actorId();
        }
        if (ctx != null && ctx.identity().runId() != null) {
            var run = graphRunMapper.selectById(ctx.identity().runId());
            if (run != null && run.getOwnerId() != null && !run.getOwnerId().isBlank()) {
                return run.getOwnerId();
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private LoadedCheckpoint hydrateCheckpoint(CompiledGraph graph, CheckpointEntity entity) {
        Map<String, Long> versions =
                entity.getChannelVersions() == null ? Map.of() : entity.getChannelVersions();
        List<BlobKey> keys = new ArrayList<>();
        for (Map.Entry<String, Long> entry : versions.entrySet()) {
            Channel<?, ?> channel = graph.channels().get(entry.getKey());
            if (channel != null && !channel.isEphemeral() && entry.getValue() != null) {
                keys.add(new BlobKey(entry.getKey(), entry.getValue()));
            }
        }

        Map<String, Object> values = new LinkedHashMap<>();
        for (Channel<?, ?> channel : graph.channels().values()) {
            values.put(channel.name(), channel.initialValue());
        }

        if (!keys.isEmpty()) {
            List<CheckpointBlobEntity> blobs =
                    checkpointBlobMapper.selectByKeys(
                            entity.getThreadId(), entity.getCheckpointNs(), keys);
            for (CheckpointBlobEntity blob : blobs) {
                Channel<Object, Object> channel =
                        (Channel<Object, Object>) graph.channels().get(blob.getChannelName());
                if (channel == null) {
                    continue;
                }
                Object decoded =
                        codecRegistry.decode(
                                blob.getCodec(),
                                blob.getSchemaVersion(),
                                blob.getPayloadBytes(),
                                channel);
                values.put(blob.getChannelName(), decoded);
            }
        }

        NextFrontier frontier =
                entity.getNextFrontier() == null ? NextFrontier.empty() : entity.getNextFrontier();
        for (Map.Entry<String, Object> entry : frontier.ephemeralValues().entrySet()) {
            values.put(entry.getKey(), entry.getValue());
        }

        return new LoadedCheckpoint(
                entity.getThreadId(),
                entity.getCheckpointNs(),
                entity.getCheckpointId(),
                entity.getParentCheckpointId(),
                entity.getGraphVersionId(),
                entity.getRunId(),
                entity.getSuperstep(),
                entity.getStatus(),
                values,
                versions,
                entity.getVersionsSeen() == null ? Map.of() : entity.getVersionsSeen(),
                frontier,
                entity.getMetadata() == null ? Map.of() : entity.getMetadata());
    }
}
