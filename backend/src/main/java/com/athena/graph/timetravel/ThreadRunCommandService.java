package com.athena.graph.timetravel;

import com.athena.common.Ids;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
            String baseCheckpointId,
            String checkpointNs,
            Map<String, Object> metadata) {
    }

    public record CreatedThreadRun(
            String id,
            String threadId,
            String branchId,
            String status,
            String baseCheckpointId,
            Instant createdAt) {
    }

    private final TimeTravelService timeTravelService;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphRunMapper graphRunMapper;
    private final Clock clock;

    public ThreadRunCommandService(
            TimeTravelService timeTravelService,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            Clock clock) {
        this.timeTravelService = timeTravelService;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphRunMapper = graphRunMapper;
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
                run.getStatus().value(),
                run.getBaseCheckpointId(),
                run.getCreatedAt());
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
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(branchId, thread.getId());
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
        String baseCheckpointId = hasText(cmd.baseCheckpointId())
                ? cmd.baseCheckpointId().trim()
                : branch.getHeadCheckpointId();

        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("run"));
        run.setThreadId(thread.getId());
        run.setBranchId(branch.getId());
        run.setGraphVersionId(thread.getDefaultGraphVersionId() != null
                ? thread.getDefaultGraphVersionId()
                : BuiltInGraphIds.CONVERSATION_GRAPH_VERSION_ID);
        run.setSessionId(thread.getSessionId());
        run.setOwnerId(thread.getOwnerId());
        run.setOrigin("user");
        run.setModelProfileId(cmd.modelProfileId());
        run.setMetadata(cmd.metadata() == null ? Map.of() : cmd.metadata());
        run.setTriggerType(triggerType);
        run.setTriggerPayload(triggerPayload);
        run.setBaseCheckpointId(baseCheckpointId);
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
