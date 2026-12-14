package com.athena.run.service;

import com.athena.common.Ids;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Run 提交、幂等防重放、技能快照构建、用户消息落库与事务后回调辅助器。
 */
final class RunSubmissionSupport {

    record AppendedUserMessage(String messageId, long sequence, List<MessagePart> parts) {
    }

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final RunRequestMapper runRequestMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final SystemPromptSettingMapper systemPromptSettingMapper;
    private final SkillService skillService;
    private final ProjectMapper projectMapper;
    private final RunResponseProjector responseProjector;

    RunSubmissionSupport(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            SkillService skillService,
            ProjectMapper projectMapper,
            RunResponseProjector responseProjector) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.runRequestMapper = runRequestMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.systemPromptSettingMapper = systemPromptSettingMapper;
        this.skillService = skillService;
        this.projectMapper = projectMapper;
        this.responseProjector = responseProjector;
    }

    RunResponse findIdempotentReplay(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint,
            String fallbackRunId) {
        RunRequestEntity existingReq = runRequestMapper.selectByScopeKey(
                ownerId, sessionId, operation.value(), requestId);
        if (existingReq == null) {
            return null;
        }
        if (!fingerprint.equals(existingReq.getRequestFingerprint())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_request_conflict");
        }
        String targetRunId = fallbackRunId != null
                ? fallbackRunId
                : (existingReq.getResult() != null
                        ? (String) existingReq.getResult().get("run_id")
                        : null);
        if (targetRunId == null) {
            return null;
        }
        RunEntity existingRun = runMapper.selectByIdSessionOwner(targetRunId, sessionId, ownerId);
        return existingRun != null ? responseProjector.toRunResponse(existingRun, true) : null;
    }

    void recordRunRequest(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint,
            Map<String, Object> result,
            Instant now) {
        RunRequestEntity reqRecord = new RunRequestEntity();
        reqRecord.setId(Ids.newId("rreq"));
        reqRecord.setOwnerId(ownerId);
        reqRecord.setSessionId(sessionId);
        reqRecord.setOperation(operation);
        reqRecord.setIdempotencyKey(requestId);
        reqRecord.setRequestFingerprint(fingerprint);
        reqRecord.setResult(result);
        reqRecord.setCreatedAt(now);
        runRequestMapper.insert(reqRecord);
    }

    AppendedUserMessage appendSessionUserMessage(
            SessionEntity session,
            String runId,
            String text,
            String replyToMessageId,
            String contextTurnIdOverride,
            Instant now) {
        long nextSeq = (session.getLastMessageSequence() != null ? session.getLastMessageSequence() : 0L) + 1L;
        session.setLastMessageSequence(nextSeq);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        String messageId = Ids.newId("msg");
        List<MessagePart> parts = MessagePart.textParts(text);
        ConversationMessageEntity convMsg = new ConversationMessageEntity();
        convMsg.setId(messageId);
        convMsg.setSessionId(session.getId());
        convMsg.setRole(ConversationMessageRole.USER);
        convMsg.setStatus(ConversationMessageStatus.COMPLETED);
        convMsg.setSequence(nextSeq);
        convMsg.setParts(parts);
        convMsg.setReplyToMessageId(replyToMessageId);
        convMsg.setRunId(runId);
        convMsg.setContextTurnId(contextTurnIdOverride != null ? contextTurnIdOverride : messageId);
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);
        return new AppendedUserMessage(messageId, nextSeq, parts);
    }

    void cancelToolCalls(List<RunToolCallEntity> calls, Instant now) {
        if (calls == null || calls.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : calls) {
            call.setStatus(RunToolCallStatus.CANCELLED);
            call.setFinishedAt(now);
            call.setErrorCode("run_cancelled");
            call.setOutcome(
                    Map.of(
                            "status",
                            "cancelled",
                            "summary",
                            "Cancelled by user",
                            "truncated",
                            false));
            runToolCallMapper.updateById(call);
        }
    }

    static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }

    static List<String> validateRequestedSkillIds(List<String> rawSkillIds) {
        if (rawSkillIds == null || rawSkillIds.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : rawSkillIds) {
            if (raw == null || raw.isBlank() || !seen.add(raw.trim())) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_skill_ids_invalid");
            }
        }
        return List.copyOf(seen);
    }

    @SuppressWarnings("null")
    RunSkillSnapshot buildSkillSnapshot(
            String ownerId, SessionEntity session, List<String> requestedSkillIds) {
        List<SkillEntity> visibleSkills = skillService.listEnabledSkillsForUser(ownerId);
        Map<String, SkillEntity> visibleById = visibleSkills.stream()
                .collect(
                        Collectors.toMap(
                                SkillEntity::getId,
                                s -> s,
                                (left, right) -> left,
                                LinkedHashMap::new));

        List<String> selectedSkillIds = resolveSelectedSkillIds(session, requestedSkillIds, visibleById);

        List<SkillSnapshotItem> skillEntries = new ArrayList<>(visibleSkills.size());
        for (SkillEntity skill : visibleSkills) {
            skillEntries.add(buildSkillSnapshotItem(skill));
        }

        return new RunSkillSnapshot(1, selectedSkillIds, skillEntries);
    }

    private List<String> resolveSelectedSkillIds(
            SessionEntity session,
            List<String> requestedSkillIds,
            Map<String, SkillEntity> visibleById) {
        if (requestedSkillIds != null && !requestedSkillIds.isEmpty()) {
            for (String reqId : requestedSkillIds) {
                if (!visibleById.containsKey(reqId)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "run_skill_ids_invalid");
                }
            }
            return requestedSkillIds;
        }
        if (session.getProjectId() == null) {
            return List.of();
        }
        ProjectEntity project = projectMapper.selectById(session.getProjectId());
        if (project == null
                || project.getDeletedAt() != null
                || project.getDefaultSkillIds() == null
                || project.getDefaultSkillIds().isEmpty()) {
            return List.of();
        }
        Set<String> inherited = new LinkedHashSet<>();
        for (String defaultId : project.getDefaultSkillIds()) {
            if (defaultId == null) {
                continue;
            }
            String trimmed = defaultId.trim();
            if (!trimmed.isEmpty() && visibleById.containsKey(trimmed)) {
                inherited.add(trimmed);
            }
        }
        return List.copyOf(inherited);
    }

    private SkillSnapshotItem buildSkillSnapshotItem(SkillEntity skill) {
        SkillVersionEntity ver = skill.getCurrentVersionId() != null
                ? skillService.getVersionEntity(skill.getCurrentVersionId())
                : null;
        SkillManifest manifest = ver != null ? ver.getManifest() : null;
        String name = manifest != null && !manifest.name().isBlank()
                ? manifest.name().trim()
                : skill.getSlug();
        String description = manifest != null ? manifest.description().trim() : "";
        String versionId = ver != null
                ? ver.getId()
                : (skill.getCurrentVersionId() != null ? skill.getCurrentVersionId() : "");
        int ordinal = ver != null && ver.getOrdinal() != null ? ver.getOrdinal() : 1;
        String versionLabel = ver != null && ver.getLabel() != null && !ver.getLabel().isBlank()
                ? ver.getLabel().trim()
                : "v" + ordinal;
        return new SkillSnapshotItem(
                skill.getId(),
                skill.getSlug(),
                name,
                description,
                skill.getVisibilityScope(),
                versionId,
                versionLabel,
                Boolean.TRUE.equals(skill.getScriptRequiresApproval()));
    }

    String resolvePromptVersionId(SystemPromptKind kind) {
        SystemPromptSettingEntity setting = systemPromptSettingMapper.selectById(kind);
        if (setting == null || setting.getCurrentVersionId() == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        return setting.getCurrentVersionId();
    }
}
