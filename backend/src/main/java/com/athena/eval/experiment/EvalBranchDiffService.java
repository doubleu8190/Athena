package com.athena.eval.experiment;

import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.experiment.EvalExperimentModels.BranchDiffResponse;
import com.athena.eval.experiment.EvalExperimentModels.CaseComparisonRow;
import com.athena.eval.experiment.EvalExperimentModels.CaseVariantOutcome;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentReportResponse;
import com.athena.eval.experiment.EvalExperimentModels.TrialTrajectoryResponse;
import com.athena.eval.experiment.EvalExperimentModels.VariantSummary;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.service.EvalAuthHelper;
import com.athena.graph.checkpoint.GraphCheckpointQueryPort;
import com.athena.graph.checkpoint.GraphCheckpointQueryPort.CheckpointRecord;
import com.athena.graph.checkpoint.GraphCheckpointQueryPort.InterruptTicketRecord;
import com.athena.graph.checkpoint.GraphCheckpointQueryPort.StepMetricRecord;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class EvalBranchDiffService {

    private final EvalTrialMapper evalTrialMapper;
    private final EvalExperimentReportService reportService;
    private final GraphCheckpointQueryPort checkpointQueryPort;

    @Autowired
    public EvalBranchDiffService(
            EvalTrialMapper evalTrialMapper,
            EvalExperimentReportService reportService,
            GraphCheckpointQueryPort checkpointQueryPort) {
        this.evalTrialMapper = evalTrialMapper;
        this.reportService = reportService;
        this.checkpointQueryPort = checkpointQueryPort;
    }

    public BranchDiffResponse getCaseBranchDiff(
            AuthContext actor, String experimentId, String caseKey, String treatmentVariantKey) {
        EvalAuthHelper.requireSuperAdmin(actor);
        ExperimentReportResponse report = reportService.getExperimentReport(actor, experimentId);
        CaseComparisonRow row = report.cases().stream()
                .filter(c -> caseKey.equals(c.caseKey()))
                .findFirst()
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "eval_case_not_found_in_experiment"));
        VariantSummary control = report.experiment().variants().stream()
                .filter(VariantSummary::isControl)
                .findFirst()
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "eval_control_variant_missing"));
        CaseVariantOutcome ctrlOut = row.variants().get(control.variantKey());
        String treatKey = treatmentVariantKey;
        if (treatKey == null || treatKey.isBlank()) {
            treatKey = row.variants().keySet().stream()
                    .filter(k -> !k.equals(control.variantKey()))
                    .findFirst()
                    .orElse(control.variantKey());
        }
        CaseVariantOutcome treatOut = row.variants().get(treatKey);
        if (ctrlOut == null || treatOut == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_variant_trial_not_found");
        }

        List<String> ctrlNodes = ctrlOut.visitedNodes() == null ? List.of() : ctrlOut.visitedNodes();
        List<String> treatNodes = treatOut.visitedNodes() == null ? List.of() : treatOut.visitedNodes();
        List<String> added = treatNodes.stream().filter(n -> !ctrlNodes.contains(n)).toList();
        List<String> removed = ctrlNodes.stream().filter(n -> !treatNodes.contains(n)).toList();
        Integer firstDivergent = findFirstDivergentIndex(ctrlNodes, treatNodes);

        List<Map<String, Object>> channelDiffs = computeCrossBranchChannelDiffs(
                ctrlOut.threadId(), ctrlOut.headCheckpointId(),
                treatOut.threadId(), treatOut.headCheckpointId());

        return new BranchDiffResponse(
                experimentId,
                caseKey,
                control.variantKey(),
                treatKey,
                ctrlOut.threadId(),
                ctrlOut.branchId(),
                ctrlOut.headCheckpointId(),
                treatOut.threadId(),
                treatOut.branchId(),
                treatOut.headCheckpointId(),
                ctrlNodes,
                treatNodes,
                added,
                removed,
                firstDivergent,
                channelDiffs);
    }

    public TrialTrajectoryResponse getTrialTrajectory(AuthContext actor, String trialId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalTrialEntity trial = evalTrialMapper.selectById(trialId);
        if (trial == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_trial_not_found");
        }
        List<String> runIds = trial.getRunIds() == null ? List.of() : trial.getRunIds();
        List<Map<String, Object>> checkpoints = new ArrayList<>();
        List<Map<String, Object>> metrics = new ArrayList<>();
        List<Map<String, Object>> interrupts = new ArrayList<>();
        for (String runId : runIds) {
            for (CheckpointRecord ck : checkpointQueryPort.listCheckpointsByRunId(runId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("checkpoint_id", ck.checkpointId());
                m.put("parent_checkpoint_id", ck.parentCheckpointId());
                m.put("checkpoint_ns", ck.checkpointNs());
                m.put("superstep", ck.superstep());
                m.put("status", ck.status());
                m.put("graph_version_id", ck.graphVersionId());
                checkpoints.add(m);
            }
            for (StepMetricRecord sm : checkpointQueryPort.listStepMetricsByRunId(runId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("node_id", sm.nodeId());
                m.put("checkpoint_ns", sm.checkpointNs());
                m.put("superstep", sm.superstep());
                m.put("duration_ms", sm.durationMs());
                m.put("input_tokens", sm.inputTokens());
                m.put("cached_input_tokens", sm.cachedInputTokens());
                m.put("output_tokens", sm.outputTokens());
                m.put("error_code", sm.errorCode());
                metrics.add(m);
            }
            for (InterruptTicketRecord it : checkpointQueryPort.listInterruptTicketsByRunId(runId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", it.id());
                m.put("interrupt_type", it.interruptType());
                m.put("status", it.status());
                m.put("resolved_by", it.resolvedBy());
                interrupts.add(m);
            }
        }
        return new TrialTrajectoryResponse(
                trial.getId(),
                trial.getThreadId(),
                trial.getBranchId(),
                trial.getBaseCheckpointId(),
                trial.getHeadCheckpointId(),
                trial.getGraphVersionId(),
                trial.getSuperstepCount() == null ? 0 : trial.getSuperstepCount(),
                trial.getVisitedNodes() == null ? List.of() : trial.getVisitedNodes(),
                trial.getVisitedSubgraphs() == null ? List.of() : trial.getVisitedSubgraphs(),
                checkpoints,
                metrics,
                interrupts);
    }

    public String extractFinalReply(String threadId, String checkpointId) {
        Map<String, Object> state = checkpointQueryPort.loadCheckpointState(threadId, checkpointId);
        Object val = state.get("final_reply");
        if (val == null) {
            val = state.get("output");
        }
        if (val == null) {
            val = state.get("answer");
        }
        return val == null ? "" : String.valueOf(val);
    }

    private List<Map<String, Object>> computeCrossBranchChannelDiffs(
            String ctrlThreadId, String ctrlCkptId, String treatThreadId, String treatCkptId) {
        Map<String, Object> ctrlState = checkpointQueryPort.loadCheckpointState(ctrlThreadId, ctrlCkptId);
        Map<String, Object> treatState = checkpointQueryPort.loadCheckpointState(treatThreadId, treatCkptId);
        Set<String> allChannels = new LinkedHashSet<>();
        allChannels.addAll(ctrlState.keySet());
        allChannels.addAll(treatState.keySet());

        List<Map<String, Object>> diffs = new ArrayList<>();
        for (String channel : allChannels) {
            Object before = ctrlState.get(channel);
            Object after = treatState.get(channel);
            String status;
            if (!ctrlState.containsKey(channel)) {
                status = "ADDED";
            } else if (!treatState.containsKey(channel)) {
                status = "REMOVED";
            } else if (Objects.equals(before, after)) {
                status = "UNCHANGED";
            } else {
                status = "MODIFIED";
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("channel", channel);
            item.put("status", status);
            item.put("before", before);
            item.put("after", after);
            diffs.add(item);
        }
        return diffs;
    }

    private static Integer findFirstDivergentIndex(List<String> a, List<String> b) {
        int min = Math.min(a.size(), b.size());
        for (int i = 0; i < min; i++) {
            if (!Objects.equals(a.get(i), b.get(i))) {
                return i;
            }
        }
        return a.size() == b.size() ? null : min;
    }
}
