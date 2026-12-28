package com.athena.graph.timetravel;

import com.athena.common.Ids;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.timetravel.GraphVersionCompatibilityChecker.CompatibilityIssue;
import com.athena.graph.timetravel.GraphVersionCompatibilityChecker.CompatibilityResult;
import com.athena.graph.timetravel.GraphVersionCompatibilityChecker.MigrationMode;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ThreadRunCommandService {

    public record CreateThreadRunCommand(
            String threadId,
            String actorId,
            boolean isSuperAdmin,
            String branchId,
            String modelProfileId,
            String userText,
            String triggerType,
            Map<String, Object> resumePayloads,
            Map<String, String> interruptNamespaces,
            String startCheckpointId,
            String checkpointNs,
            Map<String, Object> metadata) {
    }

    public record CreatedThreadRun(
            String id,
            String threadId,
            String branchId,
            String graphVersionId,
            String status,
            String startCheckpointId,
            Instant createdAt) {
    }

    public record UpgradeBranchGraphVersionCommand(
            String threadId,
            String branchId,
            String actorId,
            boolean isSuperAdmin,
            String targetGraphVersionId,
            boolean confirmGraphMigration) {
    }

    public record UpgradeBranchGraphVersionResult(
            String threadId,
            String branchId,
            String previousGraphVersionId,
            String graphVersionId,
            List<CompatibilityIssue> warnings) {
    }

    private final TimeTravelService timeTravelService;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphRunMapper graphRunMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final CheckpointMapper checkpointMapper;
    private final GraphVersionBindingResolver graphVersionBindingResolver;
    private final GraphVersionCompatibilityChecker graphVersionCompatibilityChecker;
    private final Clock clock;

    public ThreadRunCommandService(
            TimeTravelService timeTravelService,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            Clock clock) {
        this(
                timeTravelService,
                threadMapper,
                threadBranchMapper,
                graphRunMapper,
                null,
                null,
                GraphVersionBindingResolver.fallbackOnly(),
                null,
                clock);
    }

    @Autowired
    public ThreadRunCommandService(
            TimeTravelService timeTravelService,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            InterruptTicketMapper interruptTicketMapper,
            CheckpointMapper checkpointMapper,
            GraphVersionBindingResolver graphVersionBindingResolver,
            GraphVersionCompatibilityChecker graphVersionCompatibilityChecker,
            Clock clock) {
        this.timeTravelService = timeTravelService;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphRunMapper = graphRunMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.checkpointMapper = checkpointMapper;
        this.graphVersionBindingResolver = graphVersionBindingResolver;
        this.graphVersionCompatibilityChecker = graphVersionCompatibilityChecker;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public BranchTreeResponse listBranchesBySession(
            String sessionId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = threadMapper.selectBySessionId(sessionId);
        if (thread == null || (!isSuperAdmin && !thread.getOwnerId().equals(actorId))) {
            return new BranchTreeResponse(null, null, List.of());
        }
        return timeTravelService.listBranches(thread.getId(), actorId, isSuperAdmin);
    }

    @Transactional(rollbackFor = Exception.class)
    public CreatedThreadRun createQueuedUserRun(CreateThreadRunCommand cmd) {
        ThreadEntity thread = requireVisibleThread(cmd.threadId(), cmd.actorId(), cmd.isSuperAdmin());
        ThreadBranchEntity branch = requireRunnableBranch(thread, cmd.branchId());
        GraphRunEntity run = insertQueuedUserRun(thread, branch, cmd);
        return new CreatedThreadRun(
                run.getId(),
                run.getThreadId(),
                run.getBranchId(),
                run.getGraphVersionId(),
                run.getStatus().value(),
                run.getStartCheckpointId(),
                run.getCreatedAt());
    }

    @Transactional(rollbackFor = Exception.class)
    public UpgradeBranchGraphVersionResult upgradeBranchGraphVersion(UpgradeBranchGraphVersionCommand cmd) {
        if (!hasText(cmd.targetGraphVersionId())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "target_graph_version_id_required");
        }
        String targetVersionId = cmd.targetGraphVersionId().trim();
        ThreadEntity thread = requireVisibleThread(cmd.threadId(), cmd.actorId(), cmd.isSuperAdmin());
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThreadForUpdate(cmd.branchId(), thread.getId());
        if (branch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        if (graphRunMapper.countActiveByBranchId(branch.getId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "branch_has_active_run");
        }
        if (interruptTicketMapper != null && interruptTicketMapper.countPendingByBranchId(branch.getId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "branch_has_pending_interrupt");
        }
        CheckpointEntity headCheckpoint = null;
        if (checkpointMapper != null && hasText(branch.getHeadCheckpointId())) {
            headCheckpoint = checkpointMapper.selectByKey(
                    thread.getId(), GraphConstants.ROOT_NAMESPACE, branch.getHeadCheckpointId());
            if (headCheckpoint != null && headCheckpoint.getStatus() == CheckpointStatus.INTERRUPTED) {
                throw new DomainException(HttpStatus.CONFLICT, "branch_has_pending_interrupt");
            }
        }
        String previousVersionId = graphVersionBindingResolver.resolveForNewRun(thread, branch);
        List<CompatibilityIssue> warnings = List.of();
        if (graphVersionCompatibilityChecker != null) {
            CompatibilityResult compat = graphVersionCompatibilityChecker.check(
                    headCheckpoint,
                    previousVersionId,
                    targetVersionId,
                    MigrationMode.MESSAGE_BOUNDARY,
                    null);
            warnings = compat.issues();
            if (compat.requiresConfirmation() && !cmd.confirmGraphMigration()) {
                throw new DomainException(
                        HttpStatus.CONFLICT,
                        "graph_version_migration_confirmation_required",
                        "issues",
                        warnings.stream().map(CompatibilityIssue::detail).toList().toString());
            }
        }
        threadBranchMapper.updateGraphVersion(thread.getId(), branch.getId(), targetVersionId);
        return new UpgradeBranchGraphVersionResult(
                thread.getId(),
                branch.getId(),
                previousVersionId,
                targetVersionId,
                warnings);
    }

    private ThreadEntity requireVisibleThread(String threadId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = threadMapper.selectById(threadId);
        if (thread == null || (!isSuperAdmin && !thread.getOwnerId().equals(actorId))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "thread_not_found");
        }
        return thread;
    }

    private ThreadBranchEntity requireRunnableBranch(ThreadEntity thread, String requestedBranchId) {
        String branchId = hasText(requestedBranchId)
                ? requestedBranchId.trim()
                : thread.getActiveBranchId();
        if (!hasText(branchId)) {
            throw new DomainException(HttpStatus.CONFLICT, "thread_has_no_active_branch");
        }
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThreadForUpdate(branchId, thread.getId());
        if (branch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        if (graphRunMapper.countActiveByBranchId(branch.getId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "branch_has_active_run");
        }
        return branch;
    }

    private GraphRunEntity insertQueuedUserRun(
            ThreadEntity thread, ThreadBranchEntity branch, CreateThreadRunCommand cmd) {
        Instant now = clock.instant();
        GraphRunTriggerType triggerType = resolveTriggerType(cmd.triggerType(), cmd.resumePayloads());
        Map<String, Object> triggerPayload = buildTriggerPayload(triggerType, cmd);
        String startCheckpointId = hasText(cmd.startCheckpointId())
                ? cmd.startCheckpointId().trim()
                : branch.getHeadCheckpointId();

        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("run"));
        run.setThreadId(thread.getId());
        run.setBranchId(branch.getId());
        run.setGraphVersionId(graphVersionBindingResolver.resolveForNewRun(thread, branch));
        run.setSessionId(thread.getSessionId());
        run.setOwnerId(thread.getOwnerId());
        run.setOrigin("user");
        run.setModelProfileId(cmd.modelProfileId());
        run.setMetadata(cmd.metadata() == null ? Map.of() : cmd.metadata());
        run.setTriggerType(triggerType);
        run.setTriggerPayload(triggerPayload);
        run.setStartCheckpointId(startCheckpointId);
        run.setStatus(GraphRunStatus.QUEUED);
        run.setExecutionEpoch(0L);
        run.setMaxAttempts(3);
        run.setUsage(GraphRunUsage.EMPTY);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        graphRunMapper.insert(run);
        return run;
    }

    private GraphRunTriggerType resolveTriggerType(
            String rawTriggerType, Map<String, Object> resumePayloads) {
        String raw = rawTriggerType == null ? "" : rawTriggerType.trim().toUpperCase();
        if (raw.isEmpty()) {
            if (resumePayloads != null && !resumePayloads.isEmpty()) {
                return GraphRunTriggerType.RESUME_INTERRUPT;
            }
            return GraphRunTriggerType.USER_MESSAGE;
        }
        return switch (raw) {
            case "RESUME_INTERRUPT", "RESUME" -> GraphRunTriggerType.RESUME_INTERRUPT;
            case "RETRY", "FORK_RETRY" -> GraphRunTriggerType.FORK_RETRY;
            case "USER_MESSAGE" -> GraphRunTriggerType.USER_MESSAGE;
            default -> throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported_trigger_type");
        };
    }

    private Map<String, Object> buildTriggerPayload(
            GraphRunTriggerType triggerType, CreateThreadRunCommand cmd) {
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        if (triggerType == GraphRunTriggerType.RESUME_INTERRUPT) {
            if (cmd.resumePayloads() == null || cmd.resumePayloads().isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "resume_payloads_required");
            }
            triggerPayload.put("resume_payloads", cmd.resumePayloads());
            if (cmd.interruptNamespaces() != null && !cmd.interruptNamespaces().isEmpty()) {
                triggerPayload.put("interrupt_namespaces", cmd.interruptNamespaces());
            }
        }
        if (hasText(cmd.userText())) {
            triggerPayload.put("user_text", cmd.userText());
        }
        if (hasText(cmd.checkpointNs())) {
            triggerPayload.put("checkpoint_ns", cmd.checkpointNs().trim());
        }
        if (cmd.metadata() != null && !cmd.metadata().isEmpty()) {
            triggerPayload.put("metadata", cmd.metadata());
        }
        return triggerPayload;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
