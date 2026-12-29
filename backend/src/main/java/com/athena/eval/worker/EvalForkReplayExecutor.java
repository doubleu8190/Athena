package com.athena.eval.worker;

import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.snapshot.EvalSnapshotMaterializer;
import com.athena.eval.snapshot.EvalSnapshotModels.MaterializedCheckpoint;
import com.athena.graph.api.WorkflowCommandFacade;
import com.athena.graph.api.WorkflowQueryFacade;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.run.scheduler.RunDispatchOptions;
import com.athena.web.DomainException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class EvalForkReplayExecutor {

    public record ForkReplayOutcome(
            String sessionId,
            String threadId,
            String branchId,
            String baseCheckpointId,
            String headCheckpointId,
            String graphVersionId,
            String runId,
            int superstepCount,
            List<String> visitedNodes,
            List<String> visitedSubgraphs,
            int inputTokens,
            int outputTokens,
            TrajectorySummary trajectorySummary,
            String errorCode,
            boolean timedOut) {}

    private final EvalCheckpointSnapshotMapper snapshotMapper;
    private final EvalSnapshotMaterializer materializer;
    private final EvalGraphCompatibilityValidator compatibilityValidator;
    private final TimeTravelService timeTravelService;
    private final WorkflowQueryFacade workflowQueryFacade;
    private final WorkflowCommandFacade workflowCommandFacade;
    private final RunStepMetricMapper stepMetricMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final EvalInterruptHandler interrupts;
    private final Clock clock;
    private final GraphRunScheduler graphRunScheduler;

    @Autowired
    public EvalForkReplayExecutor(
            EvalCheckpointSnapshotMapper snapshotMapper,
            EvalSnapshotMaterializer materializer,
            EvalGraphCompatibilityValidator compatibilityValidator,
            TimeTravelService timeTravelService,
            WorkflowQueryFacade workflowQueryFacade,
            WorkflowCommandFacade workflowCommandFacade,
            RunStepMetricMapper stepMetricMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            GraphRunScheduler graphRunScheduler,
            EvalInterruptHandler interrupts,
            Clock clock) {
        this.snapshotMapper = snapshotMapper;
        this.materializer = materializer;
        this.compatibilityValidator = compatibilityValidator;
        this.timeTravelService = timeTravelService;
        this.workflowQueryFacade = workflowQueryFacade;
        this.workflowCommandFacade = workflowCommandFacade;
        this.stepMetricMapper = stepMetricMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.graphRunScheduler = graphRunScheduler;
        this.interrupts = interrupts;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ForkReplayOutcome executeForkReplay(
            EvalTrialEntity trial,
            EvalVersionCaseEntity versionCase,
            String ownerId,
            ExecutionOverrides overrides,
            @Nullable RunDispatchOptions dispatchOptions,
            int timeoutSeconds,
            Instant deadline) {
        EvalCasePayload payload =
                versionCase.getPayload() != null ? versionCase.getPayload() : EvalCasePayload.EMPTY;
        ExecutionOverrides safeOverrides = overrides == null ? ExecutionOverrides.EMPTY : overrides;
        EvalCheckpointSnapshotEntity snapshot =
                resolveAndValidateSnapshot(versionCase, payload, safeOverrides);

        MaterializedCheckpoint materialized =
                materializer.materialize(
                        snapshot.getId(),
                        ownerId,
                        trial.getId(),
                        safeOverrides.targetNodeOverride());
        ForkRequest forkReq = buildForkRequest(trial, snapshot, materialized, safeOverrides);
        ForkResult forkResult = timeTravelService.forkAndResume(ownerId, true, forkReq);

        RunDispatchOptions baseOptions =
                dispatchOptions != null ? dispatchOptions : RunDispatchOptions.DEFAULT;
        RunDispatchOptions effectiveDispatchOptions =
                baseOptions.withRoutingOverrides(
                        EvalExecutionOverrides.resolveRuntimeRouting(safeOverrides));

        List<InterruptDecision> decisions = new ArrayList<>();
        ApprovalPolicy approvalPolicy =
                payload.approvalPolicy() != null ? payload.approvalPolicy() : ApprovalPolicy.EMPTY;
        GraphRunEntity finished =
                driveRunToTerminal(
                        forkResult.runId(),
                        approvalPolicy,
                        new ArrayList<>(approvalPolicy.inputAnswers()),
                        decisions,
                        effectiveDispatchOptions,
                        timeoutSeconds,
                        deadline);

        boolean timedOut = isTimedOut(finished, deadline);
        String errorCode = resolveErrorCode(finished, timedOut);
        StepStats stats = collectStepStats(forkResult.runId(), snapshot.getSuperstep());
        List<ToolCallAuditEntity> audits =
                forkResult.runId() == null
                        ? List.of()
                        : toolCallAuditMapper.listByRunId(forkResult.runId());
        List<String> observedTools = extractObservedTools(audits);
        String headCkptId = resolveHeadCheckpointId(finished, forkResult);
        String effectiveGraphVersion =
                resolveEffectiveGraphVersion(finished, safeOverrides, snapshot);

        return new ForkReplayOutcome(
                materialized.sessionId(),
                materialized.threadId(),
                forkResult.branchId(),
                forkResult.forkCheckpointId(),
                headCkptId,
                effectiveGraphVersion,
                forkResult.runId(),
                stats.deltaSupersteps(),
                stats.visitedNodes(),
                stats.visitedSubgraphs(),
                usageToken(finished, "input_tokens"),
                usageToken(finished, "output_tokens"),
                new TrajectorySummary(observedTools, audits.size(), 0L, 1, decisions),
                errorCode,
                timedOut);
    }

    private record StepStats(
            int deltaSupersteps, List<String> visitedNodes, List<String> visitedSubgraphs) {}

    private EvalCheckpointSnapshotEntity resolveAndValidateSnapshot(
            EvalVersionCaseEntity versionCase,
            EvalCasePayload payload,
            ExecutionOverrides overrides) {
        String snapshotId =
                versionCase.getCheckpointSnapshotId() != null
                        ? versionCase.getCheckpointSnapshotId()
                        : payload.checkpointSnapshotId();
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_checkpoint_snapshot_id_required");
        }
        EvalCheckpointSnapshotEntity snapshot = snapshotMapper.selectById(snapshotId.trim());
        if (snapshot == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_checkpoint_snapshot_not_found");
        }
        if (overrides.graphVersionId() != null
                && !Boolean.TRUE.equals(overrides.crossVersionCompatibleConfirmed())) {
            compatibilityValidator.validateOrThrow(
                    snapshot, overrides.graphVersionId(), overrides.targetNodeOverride());
        }
        return snapshot;
    }

    private static ForkRequest buildForkRequest(
            EvalTrialEntity trial,
            EvalCheckpointSnapshotEntity snapshot,
            MaterializedCheckpoint materialized,
            ExecutionOverrides overrides) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("eval_trial_id", trial.getId());
        metadata.put("snapshot_id", snapshot.getId());
        metadata.put("source", "eval_fork_replay");
        return new ForkRequest(
                materialized.threadId(),
                materialized.baseCheckpointId(),
                materialized.branchId(),
                "eval-" + trial.getId(),
                ForkReason.EVAL_REPLAY,
                overrides.statePatch(),
                overrides.modelProfileId(),
                overrides.graphVersionId(),
                true,
                null,
                false,
                trial.getId(),
                metadata,
                snapshot.getSourceCheckpointNs() == null ? "" : snapshot.getSourceCheckpointNs(),
                overrides.promptVersionId());
    }

    private boolean isTimedOut(GraphRunEntity finished, Instant deadline) {
        return clock.instant().isAfter(deadline)
                && (finished == null || finished.getStatus() != GraphRunStatus.COMPLETED);
    }

    private static String resolveErrorCode(GraphRunEntity finished, boolean timedOut) {
        if (timedOut) {
            return "eval_trial_timeout";
        }
        if (finished == null) {
            return "eval_run_missing";
        }
        if (finished.getStatus() != GraphRunStatus.COMPLETED) {
            return finished.getErrorCode() != null
                    ? finished.getErrorCode()
                    : finished.getStatus().value();
        }
        return null;
    }

    private StepStats collectStepStats(String runId, Integer baseSuperstepRaw) {
        List<RunStepMetricEntity> metrics =
                runId == null ? List.of() : stepMetricMapper.listByRunId(runId);
        Set<String> visitedNodes = new LinkedHashSet<>();
        Set<String> visitedSubgraphs = new LinkedHashSet<>();
        int maxStep = 0;
        for (RunStepMetricEntity m : metrics) {
            if (m.getNodeId() != null && !m.getNodeId().isBlank()) {
                visitedNodes.add(m.getNodeId());
            }
            if (m.getCheckpointNs() != null && !m.getCheckpointNs().isBlank()) {
                visitedSubgraphs.add(m.getCheckpointNs());
            }
            if (m.getSuperstep() != null && m.getSuperstep() > maxStep) {
                maxStep = m.getSuperstep();
            }
        }
        int baseSuperstep = baseSuperstepRaw == null ? 0 : baseSuperstepRaw;
        int deltaSupersteps = metrics.isEmpty() ? 0 : Math.max(1, maxStep - baseSuperstep + 1);
        return new StepStats(
                deltaSupersteps, new ArrayList<>(visitedNodes), new ArrayList<>(visitedSubgraphs));
    }

    private static List<String> extractObservedTools(List<ToolCallAuditEntity> audits) {
        return audits.stream()
                .map(tc -> tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId())
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList();
    }

    private String resolveHeadCheckpointId(GraphRunEntity finished, ForkResult forkResult) {
        if (finished != null && finished.getHeadCheckpointId() != null) {
            return finished.getHeadCheckpointId();
        }
        return resolveLatestHeadCheckpoint(forkResult.runId(), forkResult.headCheckpointId());
    }

    private static String resolveEffectiveGraphVersion(
            GraphRunEntity finished,
            ExecutionOverrides overrides,
            EvalCheckpointSnapshotEntity snapshot) {
        if (finished != null && finished.getGraphVersionId() != null) {
            return finished.getGraphVersionId();
        }
        return overrides.graphVersionId() != null
                ? overrides.graphVersionId()
                : snapshot.getSourceGraphVersionId();
    }

    private static int usageToken(GraphRunEntity finished, String key) {
        if (finished == null || finished.getUsage() == null) {
            return 0;
        }
        Integer val =
                switch (key) {
                    case "input_tokens" -> finished.getUsage().inputTokens();
                    case "output_tokens" -> finished.getUsage().outputTokens();
                    default -> null;
                };
        return val == null ? 0 : val;
    }

    private GraphRunEntity driveRunToTerminal(
            String runId,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            RunDispatchOptions dispatchOptions,
            int timeoutSeconds,
            Instant deadline) {
        if (runId == null) {
            return null;
        }
        int maxIterations = 20;
        for (int i = 0; i < maxIterations; i++) {
            if (clock.instant().isAfter(deadline)) {
                return workflowQueryFacade.findRun(runId).orElse(null);
            }
            GraphRunEntity claimed =
                    workflowCommandFacade
                            .claimRunById(
                                    runId,
                                    "eval-fork-" + runId,
                                    Math.max(30, timeoutSeconds),
                                    Math.max(30, timeoutSeconds))
                            .orElse(null);
            if (claimed != null && graphRunScheduler != null) {
                graphRunScheduler.executeClaimedRun(claimed, dispatchOptions);
            }
            GraphRunEntity current = workflowQueryFacade.findRun(runId).orElse(null);
            if (current == null || current.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
                return current;
            }
            if (!interrupts.resolve(current, approvalPolicy, inputAnswers, decisions)) {
                return current;
            }
        }
        return workflowQueryFacade.findRun(runId).orElse(null);
    }

    private String resolveLatestHeadCheckpoint(String runId, String fallback) {
        if (runId == null) {
            return fallback;
        }
        List<CheckpointEntity> list = workflowQueryFacade.listCheckpointsByRunId(runId);
        if (list == null || list.isEmpty()) {
            return fallback;
        }
        return list.getLast().getCheckpointId();
    }

    private static int intOf(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }
}
