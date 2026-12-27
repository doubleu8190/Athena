package com.athena.graph.timetravel;

import com.athena.web.DomainException;
import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.timetravel.TimeTravelModels.ActivateBranchResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessageItem;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessagesResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchSummary;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelModels.SiblingBranchRef;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TimeTravelService {

    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final GraphRunMapper graphRunMapper;
    private final ConversationMessageViewMapper messageViewMapper;
    private final Clock clock;
    private final com.athena.graph.checkpoint.mapper.GraphVersionMapper graphVersionMapper;
    private final GraphVersionBindingResolver graphVersionBindingResolver;
    private final GraphVersionCompatibilityChecker graphVersionCompatibilityChecker;

    public TimeTravelService(
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            GraphRunMapper graphRunMapper,
            ConversationMessageViewMapper messageViewMapper,
            com.athena.graph.checkpoint.mapper.GraphVersionMapper graphVersionMapper,
            Clock clock) {
        this(
                threadMapper,
                threadBranchMapper,
                checkpointMapper,
                checkpointBlobMapper,
                graphRunMapper,
                messageViewMapper,
                graphVersionMapper,
                GraphVersionBindingResolver.fallbackOnly(),
                new GraphVersionCompatibilityChecker(graphVersionMapper, null, null),
                clock);
    }

    @Autowired
    public TimeTravelService(
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            GraphRunMapper graphRunMapper,
            ConversationMessageViewMapper messageViewMapper,
            com.athena.graph.checkpoint.mapper.GraphVersionMapper graphVersionMapper,
            GraphVersionBindingResolver graphVersionBindingResolver,
            GraphVersionCompatibilityChecker graphVersionCompatibilityChecker,
            Clock clock) {
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.graphRunMapper = graphRunMapper;
        this.messageViewMapper = messageViewMapper;
        this.graphVersionMapper = graphVersionMapper;
        this.graphVersionBindingResolver = graphVersionBindingResolver;
        this.graphVersionCompatibilityChecker = graphVersionCompatibilityChecker;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public ForkResult forkAndResume(String actorId, boolean isSuperAdmin, ForkRequest req) {
        if (req == null || req.threadId() == null || req.threadId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "thread_id_required");
        }
        ThreadEntity thread = requireVisibleThread(req.threadId(), actorId, isSuperAdmin);
        boolean hasStatePatch = req.statePatch() != null && !req.statePatch().isEmpty();
        boolean hasGraphOverride = req.overrideGraphVersionId() != null && !req.overrideGraphVersionId().isBlank();
        if ((hasStatePatch || hasGraphOverride) && !isSuperAdmin) {
            throw new DomainException(HttpStatus.FORBIDDEN, "time_travel_patch_forbidden");
        }

        String effectiveNs = req.checkpointNs() == null ? GraphConstants.ROOT_NAMESPACE : req.checkpointNs();
        ThreadBranchEntity sourceBranch = requireSourceBranch(thread, req.sourceBranchId());
        CheckpointEntity targetCheckpoint = resolveForkBaseCheckpoint(
                thread.getId(), effectiveNs, req.targetCheckpointId(), hasStatePatch);
        String baseCheckpointId = targetCheckpoint == null ? null : targetCheckpoint.getCheckpointId();
        long forkAfterSeq = computeForkAfterSequence(thread.getId(), sourceBranch.getId(), targetCheckpoint);
        ForkReason forkReason = req.forkReason() == null ? ForkReason.USER_RETRY : req.forkReason();
        Instant now = clock.instant();

        String effectiveGraphVersionId = graphVersionBindingResolver.resolveForFork(
                thread, sourceBranch, targetCheckpoint, req.overrideGraphVersionId());
        validateCrossGraphMigrationIfNeeded(targetCheckpoint, effectiveGraphVersionId, req);

        ThreadBranchEntity newBranch = insertForkBranch(
                thread.getId(),
                sourceBranch.getId(),
                baseCheckpointId,
                forkAfterSeq,
                forkReason,
                effectiveGraphVersionId,
                req,
                now);

        String headCheckpointId = baseCheckpointId;
        GraphRunEntity queuedRun = null;
        if (req.resumeImmediately() || hasStatePatch) {
            GraphRunEntity run = insertForkRun(
                    thread, newBranch, sourceBranch.getId(), headCheckpointId, effectiveGraphVersionId, forkReason, req, hasStatePatch, now);
            headCheckpointId = applyStatePatchIfPresent(
                    thread.getId(), effectiveNs, newBranch.getId(), targetCheckpoint, run, effectiveGraphVersionId, req.statePatch(), hasStatePatch, headCheckpointId, now);
            if (req.resumeImmediately()) {
                queuedRun = run;
            }
        }

        String activeBranchId = maybeActivateBranch(thread, newBranch.getId(), forkReason, req.activateBranch());
        return buildForkResult(thread.getId(), newBranch, baseCheckpointId, headCheckpointId, forkAfterSeq, forkReason, activeBranchId, queuedRun);
    }

    private String applyStatePatchIfPresent(
            String threadId,
            String checkpointNs,
            String branchId,
            CheckpointEntity targetCheckpoint,
            GraphRunEntity run,
            String graphVersionId,
            Map<String, Object> statePatch,
            boolean hasStatePatch,
            String fallbackHeadId,
            Instant now) {
        if (!hasStatePatch) {
            return fallbackHeadId;
        }
        CheckpointEntity patchCkpt = createPatchCheckpoint(
                threadId, checkpointNs, targetCheckpoint, run.getId(), graphVersionId, statePatch, now);
        String newHeadId = patchCkpt.getCheckpointId();
        run.setBaseCheckpointId(newHeadId);
        run.setHeadCheckpointId(newHeadId);
        graphRunMapper.updateById(run);
        threadBranchMapper.updateHeadCheckpoint(threadId, branchId, newHeadId);
        return newHeadId;
    }

    private static ForkResult buildForkResult(
            String threadId,
            ThreadBranchEntity newBranch,
            String baseCheckpointId,
            String headCheckpointId,
            long forkAfterSeq,
            ForkReason forkReason,
            String activeBranchId,
            GraphRunEntity queuedRun) {
        return new ForkResult(
                threadId,
                newBranch.getId(),
                newBranch.getName(),
                baseCheckpointId,
                headCheckpointId,
                forkAfterSeq,
                forkReason.value(),
                activeBranchId,
                queuedRun == null ? null : queuedRun.getId(),
                queuedRun == null ? null : queuedRun.getStatus().value());
    }

    private ThreadBranchEntity requireSourceBranch(ThreadEntity thread, String requestedBranchId) {
        String sourceBranchId = requestedBranchId != null && !requestedBranchId.isBlank()
                ? requestedBranchId
                : thread.getActiveBranchId();
        if (sourceBranchId == null || sourceBranchId.isBlank()) {
            throw new DomainException(HttpStatus.CONFLICT, "thread_has_no_active_branch");
        }
        ThreadBranchEntity sourceBranch = threadBranchMapper.selectByIdAndThread(sourceBranchId, thread.getId());
        if (sourceBranch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        return sourceBranch;
    }

    private CheckpointEntity resolveForkBaseCheckpoint(
            String threadId, String checkpointNs, String targetCheckpointId, boolean hasStatePatch) {
        CheckpointEntity target = resolveTargetCheckpoint(threadId, checkpointNs, targetCheckpointId);
        if (target == null && targetCheckpointId != null && !targetCheckpointId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "checkpoint_not_found");
        }
        if (target != null
                && target.getStatus() == CheckpointStatus.INTERRUPTED
                && !hasStatePatch
                && target.getParentCheckpointId() != null) {
            CheckpointEntity parent = checkpointMapper.selectByKey(
                    threadId, checkpointNs, target.getParentCheckpointId());
            return parent != null ? parent : target;
        }
        return target;
    }

    private ThreadBranchEntity insertForkBranch(
            String threadId,
            String sourceBranchId,
            String baseCheckpointId,
            long forkAfterSeq,
            ForkReason forkReason,
            String graphVersionId,
            ForkRequest req,
            Instant now) {
        ThreadBranchEntity newBranch = new ThreadBranchEntity();
        newBranch.setId(Ids.newId("br"));
        newBranch.setThreadId(threadId);
        newBranch.setName(req.branchName() != null && !req.branchName().isBlank()
                ? req.branchName().trim()
                : "branch-" + newBranch.getId().substring(Math.max(0, newBranch.getId().length() - 6)));
        newBranch.setBaseCheckpointId(baseCheckpointId);
        newBranch.setHeadCheckpointId(baseCheckpointId);
        newBranch.setCreatedFromBranchId(sourceBranchId);
        newBranch.setForkAfterSequence(forkAfterSeq);
        newBranch.setForkReason(forkReason.value());
        newBranch.setGraphVersionId(graphVersionId);
        newBranch.setMetadata(req.metadata() == null ? Map.of() : new LinkedHashMap<>(req.metadata()));
        newBranch.setStatus(forkReason == ForkReason.EVAL_REPLAY
                ? ThreadBranchStatus.EVAL
                : ThreadBranchStatus.ACTIVE);
        newBranch.setCreatedAt(now);
        newBranch.setUpdatedAt(now);
        threadBranchMapper.insert(newBranch);
        return newBranch;
    }

    private void validateCrossGraphMigrationIfNeeded(
            CheckpointEntity targetCheckpoint, String effectiveGraphVersionId, ForkRequest req) {
        if (req.overrideGraphVersionId() == null || req.overrideGraphVersionId().isBlank()) {
            return;
        }
        String sourceVersionId = targetCheckpoint == null ? null : targetCheckpoint.getGraphVersionId();
        boolean isCrossVersion = sourceVersionId != null
                && !sourceVersionId.isBlank()
                && !sourceVersionId.equals(effectiveGraphVersionId);
        if (!isCrossVersion) {
            return;
        }
        boolean confirmed = req.confirmGraphMigration()
                || req.forkReason() == ForkReason.EVAL_REPLAY
                || (req.metadata() != null && Boolean.TRUE.equals(req.metadata().get("confirm_graph_migration")));
        var targetVer = graphVersionMapper.selectById(effectiveGraphVersionId);
        if (targetVer == null) {
            if (!confirmed) {
                throw new DomainException(
                        HttpStatus.CONFLICT, "graph_version_migration_confirmation_required");
            }
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "override_graph_version_not_found");
        }
        if (!confirmed) {
            if (targetVer.getStatus() == com.athena.graph.checkpoint.enums.GraphVersionStatus.PUBLISHED) {
                GraphVersionCompatibilityChecker.CompatibilityResult compat = graphVersionCompatibilityChecker.check(
                        targetCheckpoint,
                        sourceVersionId,
                        effectiveGraphVersionId,
                        GraphVersionCompatibilityChecker.MigrationMode.MID_GRAPH_RESUME,
                        null);
                if (compat.requiresConfirmation()) {
                    throw new DomainException(
                            HttpStatus.CONFLICT,
                            "graph_version_migration_confirmation_required",
                            "issues",
                            compat.issues().stream().map(GraphVersionCompatibilityChecker.CompatibilityIssue::detail).toList().toString());
                }
            }
            throw new DomainException(
                    HttpStatus.CONFLICT, "graph_version_migration_confirmation_required");
        }
    }

    private GraphRunEntity insertForkRun(
            ThreadEntity thread,
            ThreadBranchEntity newBranch,
            String sourceBranchId,
            String headCheckpointId,
            String effectiveGraphVersionId,
            ForkReason forkReason,
            ForkRequest req,
            boolean hasStatePatch,
            Instant now) {
        boolean hasUserInput = req.newUserInput() != null && !req.newUserInput().isEmpty();
        GraphRunTriggerType triggerType = resolveForkTriggerType(hasUserInput, forkReason);
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        if (hasUserInput) {
            triggerPayload.putAll(req.newUserInput());
        }
        if (hasStatePatch) {
            triggerPayload.put("state_patch", req.statePatch());
        }
        if (req.checkpointNs() != null && !req.checkpointNs().isBlank()) {
            triggerPayload.put("checkpoint_ns", req.checkpointNs().trim());
        }
        if (req.overridePromptVersionId() != null && !req.overridePromptVersionId().isBlank()) {
            triggerPayload.put("override_prompt_version_id", req.overridePromptVersionId().trim());
        }
        if (req.checkpointNs() != null && !req.checkpointNs().isEmpty()) {
            triggerPayload.put("checkpoint_ns", req.checkpointNs());
        }

        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("run"));
        run.setThreadId(thread.getId());
        run.setBranchId(newBranch.getId());
        run.setGraphVersionId(effectiveGraphVersionId);
        run.setSessionId(thread.getSessionId());
        run.setOwnerId(thread.getOwnerId());
        run.setOrigin(forkReason == ForkReason.EVAL_REPLAY ? "eval" : "user");
        run.setEvalTrialId(req.evalTrialId());
        run.setModelProfileId(req.overrideModelProfileId());
        run.setMetadata(Map.of("fork_reason", forkReason.value(), "source_branch_id", sourceBranchId));
        run.setTriggerType(triggerType);
        run.setTriggerPayload(triggerPayload);
        run.setBaseCheckpointId(headCheckpointId);
        run.setStatus(req.resumeImmediately() ? GraphRunStatus.QUEUED : GraphRunStatus.COMPLETED);
        run.setExecutionEpoch(0L);
        run.setMaxAttempts(3);
        run.setUsage(GraphRunUsage.EMPTY);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        if (!req.resumeImmediately()) {
            run.setFinishedAt(now);
        }
        graphRunMapper.insert(run);
        return run;
    }

    private static GraphRunTriggerType resolveForkTriggerType(boolean hasUserInput, ForkReason forkReason) {
        if (hasUserInput) {
            return GraphRunTriggerType.USER_MESSAGE;
        }
        return forkReason == ForkReason.EVAL_REPLAY
                ? GraphRunTriggerType.EVAL_REPLAY
                : GraphRunTriggerType.FORK_RETRY;
    }

    private String maybeActivateBranch(
            ThreadEntity thread, String newBranchId, ForkReason forkReason, boolean activate) {
        if (activate && forkReason != ForkReason.EVAL_REPLAY) {
            threadMapper.updateActiveBranch(thread.getId(), newBranchId);
            return newBranchId;
        }
        return thread.getActiveBranchId();
    }

    public BranchTreeResponse listBranches(String threadId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = requireVisibleThread(threadId, actorId, isSuperAdmin);
        List<ThreadBranchEntity> rows = threadBranchMapper.listByThreadId(thread.getId());
        String activeId = thread.getActiveBranchId();
        String defaultVersionId = thread.getDefaultGraphVersionId();
        List<BranchSummary> summaries = rows.stream()
                .map(row -> BranchSummary.fromEntity(row, activeId, defaultVersionId))
                .toList();
        return new BranchTreeResponse(thread.getId(), activeId, summaries);
    }

    @Transactional(rollbackFor = Exception.class)
    public ActivateBranchResponse activateBranch(
            String threadId, String branchId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = requireVisibleThread(threadId, actorId, isSuperAdmin);
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(branchId, thread.getId());
        if (branch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        threadMapper.updateActiveBranch(thread.getId(), branch.getId());
        List<BranchMessageItem> messages = loadBranchMessagesWithSiblings(
                thread.getId(), branch.getId(), branch.getId());
        GraphRunEntity activeRun = findActiveRunForBranch(thread.getId(), branch.getId());
        return new ActivateBranchResponse(
                thread.getId(),
                branch.getId(),
                branch.getHeadCheckpointId(),
                messages,
                activeRun == null ? null : activeRun.getId(),
                activeRun == null ? null : activeRun.getStatus().value());
    }

    public BranchMessagesResponse listBranchMessages(
            String threadId, String branchId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = requireVisibleThread(threadId, actorId, isSuperAdmin);
        String effectiveBranchId = branchId == null || branchId.isBlank()
                ? thread.getActiveBranchId()
                : branchId;
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(effectiveBranchId, thread.getId());
        if (branch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        List<BranchMessageItem> messages = loadBranchMessagesWithSiblings(
                thread.getId(), branch.getId(), thread.getActiveBranchId());
        return new BranchMessagesResponse(
                thread.getId(),
                branch.getId(),
                thread.getActiveBranchId(),
                messages);
    }

    public List<BranchMessageItem> loadBranchMessagesWithSiblings(
            String threadId, String branchId, String activeBranchId) {
        List<ConversationMessageViewEntity> messages =
                messageViewMapper.listAncestorChainMessages(threadId, branchId);
        List<ThreadBranchEntity> allBranches = threadBranchMapper.listByThreadId(threadId);
        Map<String, List<ThreadBranchEntity>> forksByBaseCkpt = new HashMap<>();
        for (ThreadBranchEntity b : allBranches) {
            if (b.getBaseCheckpointId() != null && b.getStatus() == ThreadBranchStatus.ACTIVE) {
                forksByBaseCkpt.computeIfAbsent(b.getBaseCheckpointId(), k -> new ArrayList<>()).add(b);
            }
        }
        List<BranchMessageItem> result = new ArrayList<>(messages.size());
        for (ConversationMessageViewEntity msg : messages) {
            List<ThreadBranchEntity> forks = forksByBaseCkpt.getOrDefault(msg.getCheckpointId(), List.of());
            List<SiblingBranchRef> siblings = List.of();
            if (!forks.isEmpty()) {
                siblings = new ArrayList<>(forks.size() + 1);
                String originBranchId = msg.getBranchId();
                boolean originIncluded = false;
                for (ThreadBranchEntity f : forks) {
                    if (f.getId().equals(originBranchId)) {
                        originIncluded = true;
                    }
                    siblings.add(new SiblingBranchRef(
                            f.getId(),
                            f.getName(),
                            f.getForkReason() == null ? ForkReason.ROOT.value() : f.getForkReason(),
                            f.getId().equals(activeBranchId),
                            f.getHeadCheckpointId()));
                }
                if (!originIncluded) {
                    ThreadBranchEntity origin = allBranches.stream()
                            .filter(b -> b.getId().equals(originBranchId))
                            .findFirst()
                            .orElse(null);
                    if (origin != null) {
                        siblings.add(0, new SiblingBranchRef(
                                origin.getId(),
                                origin.getName(),
                                origin.getForkReason() == null ? ForkReason.ROOT.value() : origin.getForkReason(),
                                origin.getId().equals(activeBranchId),
                                origin.getHeadCheckpointId()));
                    }
                }
            }
            result.add(BranchMessageItem.fromEntity(msg, siblings));
        }
        return result;
    }

    private CheckpointEntity createPatchCheckpoint(
            String threadId,
            String checkpointNs,
            CheckpointEntity baseCheckpoint,
            String runId,
            String graphVersionId,
            Map<String, Object> statePatch,
            Instant now) {
        String effectiveNs = checkpointNs == null ? GraphConstants.ROOT_NAMESPACE : checkpointNs;
        Map<String, Long> newVersions = new LinkedHashMap<>(
                baseCheckpoint == null || baseCheckpoint.getChannelVersions() == null
                        ? Map.of()
                        : baseCheckpoint.getChannelVersions());
        for (Map.Entry<String, Object> entry : statePatch.entrySet()) {
            String channelName = entry.getKey();
            Object value = entry.getValue();
            String codec = JacksonJsonStateCodec.defaultCodecId(
                    value == null ? Object.class : value.getClass());
            int schemaVersion = 1;
            Long existingVersion = newVersions.get(channelName);
            if (existingVersion != null) {
                List<CheckpointBlobEntity> blobs = checkpointBlobMapper.selectByKeys(
                        threadId, effectiveNs, List.of(new BlobKey(channelName, existingVersion)));
                CheckpointBlobEntity existingBlob = blobs == null || blobs.isEmpty() ? null : blobs.getFirst();
                if (existingBlob != null) {
                    codec = existingBlob.getCodec();
                    schemaVersion = existingBlob.getSchemaVersion();
                }
            }
            byte[] encoded;
            try {
                encoded = JacksonConfig.sharedJsonMapper().writeValueAsBytes(value);
            } catch (IOException e) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "state_patch_serialization_failed");
            }
            long blobVersion = checkpointBlobMapper.nextBlobVersion();
            CheckpointBlobEntity blob = new CheckpointBlobEntity();
            blob.setThreadId(threadId);
            blob.setCheckpointNs(effectiveNs);
            blob.setChannelName(channelName);
            blob.setVersion(blobVersion);
            blob.setCodec(codec);
            blob.setSchemaVersion(schemaVersion);
            blob.setPayloadSha256(Hashes.sha256Hex(encoded));
            blob.setByteSize((long) encoded.length);
            blob.setPayloadBytes(encoded);
            blob.setCreatedAt(now);
            checkpointBlobMapper.insert(blob);
            newVersions.put(channelName, blobVersion);
        }

        CheckpointEntity patch = new CheckpointEntity();
        patch.setThreadId(threadId);
        patch.setCheckpointNs(effectiveNs);
        patch.setCheckpointId(Ids.newId("ckpt"));
        patch.setParentCheckpointId(baseCheckpoint == null ? null : baseCheckpoint.getCheckpointId());
        patch.setGraphVersionId(graphVersionId);
        patch.setRunId(runId);
        patch.setSuperstep(baseCheckpoint == null ? 0 : baseCheckpoint.getSuperstep() + 1);
        patch.setStatus(CheckpointStatus.COMMITTED);
        patch.setChannelVersions(newVersions);
        patch.setVersionsSeen(baseCheckpoint == null || baseCheckpoint.getVersionsSeen() == null
                ? Map.of()
                : baseCheckpoint.getVersionsSeen());
        patch.setNextFrontier(NextFrontier.empty());
        patch.setMetadata(Map.of(
                "patch", true,
                "patched_channels", List.copyOf(statePatch.keySet())));
        patch.setCreatedAt(now);
        checkpointMapper.insert(patch);
        return patch;
    }

    private long computeForkAfterSequence(
            String threadId, String sourceBranchId, CheckpointEntity targetCheckpoint) {
        if (targetCheckpoint == null) {
            return 0L;
        }
        String cursor = targetCheckpoint.getCheckpointId();
        int guard = 0;
        while (cursor != null && guard < 128) {
            long seq = messageViewMapper.selectMaxSequenceAtCheckpoint(threadId, sourceBranchId, cursor);
            if (seq > 0L) {
                return seq;
            }
            CheckpointEntity current = checkpointMapper.selectByKey(
                    threadId, GraphConstants.ROOT_NAMESPACE, cursor);
            if (current == null) {
                break;
            }
            cursor = current.getParentCheckpointId();
            guard++;
        }
        return 0L;
    }

    private CheckpointEntity resolveTargetCheckpoint(String threadId, String checkpointNs, String checkpointId) {
        if (checkpointId == null || checkpointId.isBlank()) {
            return null;
        }
        return checkpointMapper.selectByKey(threadId, checkpointNs, checkpointId.trim());
    }

    private ThreadEntity requireVisibleThread(String threadId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = threadMapper.selectById(threadId);
        if (thread == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "thread_not_found");
        }
        if (!isSuperAdmin && !thread.getOwnerId().equals(actorId)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "thread_not_found");
        }
        return thread;
    }

    private GraphRunEntity findActiveRunForBranch(String threadId, String branchId) {
        List<GraphRunEntity> runs = graphRunMapper.listByThreadAndBranch(threadId, branchId);
        if (runs == null || runs.isEmpty()) {
            return null;
        }
        for (GraphRunEntity run : runs) {
            if (run.getStatus() == GraphRunStatus.QUEUED
                    || run.getStatus() == GraphRunStatus.RUNNING
                    || run.getStatus() == GraphRunStatus.WAITING_FOR_INTERACTION
                    || run.getStatus() == GraphRunStatus.CANCELLING) {
                return run;
            }
        }
        return null;
    }
}
