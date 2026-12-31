package com.athena.conversation.projection;

import com.athena.common.Ids;
import com.athena.conversation.context.CanonicalHistoryChannel;
import com.athena.conversation.context.CanonicalHistoryEntry;
import com.athena.graph.checkpoint.CheckpointCommitListener;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.MessagePart;
import com.athena.graph.runtime.ExecutionIdentity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 监听图引擎检查点提交事件，将根命名空间中的规范历史消息与中断卡片投影至会话消息视图表。 */
@Component
public class ConversationMessageProjector implements CheckpointCommitListener {

    private static final String MESSAGE_VIEW_ID_PREFIX = "cmv";
    private static final String PART_TYPE_INTERACTION_CARD = "interaction_card";
    private static final String PART_TYPE_TEXT = "text";
    private static final String ROLE_INTERACTION = "INTERACTION";
    private static final String ROLE_USER = "USER";
    private static final String ROLE_ASSISTANT = "ASSISTANT";
    private static final String STATUS_PENDING = "PENDING";
    private static final String STATUS_COMPLETED = "COMPLETED";
    private static final String METADATA_KEY_PARTS = "parts";

    private final ConversationMessageViewMapper messageViewMapper;
    private final ThreadBranchMapper threadBranchMapper;

    @Autowired
    public ConversationMessageProjector(
            ConversationMessageViewMapper messageViewMapper,
            ThreadBranchMapper threadBranchMapper) {
        this.messageViewMapper = Objects.requireNonNull(messageViewMapper, "messageViewMapper");
        this.threadBranchMapper = threadBranchMapper;
    }

    @Override
    public void onSuperstepCommitted(ExecutionIdentity identity, SuperstepCommitRequest request) {
        if (!GraphConstants.ROOT_NAMESPACE.equals(request.checkpointNs())) {
            return;
        }
        List<CanonicalHistoryEntry> messages = filterHistoryEntries(request.projectedMessages());
        if (messages.isEmpty()) {
            messages =
                    extractNewProjectedMessages(
                            request.previousChannelValues(), request.channelValues());
        }
        ProjectionTarget target =
                new ProjectionTarget(
                        identity,
                        request.threadId(),
                        request.branchId(),
                        request.checkpointId(),
                        Instant.now());
        insertMessages(target, messages);
        if (!containsAssistantMessage(messages)) {
            String finalAnswer =
                    extractNewFinalAnswer(request.previousChannelValues(), request.channelValues());
            if (finalAnswer != null) {
                insertFinalAnswerMessage(target, finalAnswer);
            }
        }
    }

    @Override
    public void onInterruptCommitted(ExecutionIdentity identity, InterruptCommitRequest request) {
        ProjectionTarget target =
                new ProjectionTarget(
                        identity,
                        request.threadId(),
                        request.branchId(),
                        request.checkpointId(),
                        Instant.now());
        insertInterruptCards(target, request.interrupts());
    }

    void insertInterruptCards(
            ProjectionTarget target, @Nullable List<BubbledInterrupt> interrupts) {
        if (interrupts == null || interrupts.isEmpty()) {
            return;
        }
        long nextSeq = resolveNextSequence(target.branchId(), target.threadId());
        for (BubbledInterrupt interrupt : interrupts) {
            var spec = interrupt.spec();
            if (spec == null) {
                continue;
            }
            Map<String, Object> cardPart = new LinkedHashMap<>();
            cardPart.put("type", PART_TYPE_INTERACTION_CARD);
            cardPart.put("interrupt_id", spec.interruptId());
            cardPart.put("interrupt_type", spec.type().value());
            cardPart.put("payload", spec.payload());
            cardPart.put("editable_schema", spec.editableSchema());

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("interrupt_id", spec.interruptId());
            meta.put("interrupt_type", spec.type().value());
            meta.put("checkpoint_ns", interrupt.checkpointNs());
            meta.put("task_id", interrupt.taskId());

            ConversationMessageViewEntity view = new ConversationMessageViewEntity();
            view.setId(Ids.newId(MESSAGE_VIEW_ID_PREFIX));
            view.setThreadId(target.threadId());
            view.setBranchId(target.branchId());
            view.setRunId(target.identity().runId());
            view.setSessionId(target.identity().sessionId());
            view.setCheckpointId(target.checkpointId());
            view.setSequence(nextSeq++);
            view.setRole(ROLE_INTERACTION);
            view.setStatus(STATUS_PENDING);
            view.setParts(List.of(MessagePart.fromMap(cardPart)));
            view.setMetadata(meta);
            view.setCreatedAt(target.now());
            view.setCompletedAt(null);
            messageViewMapper.insert(view);
        }
    }

    void insertMessages(ProjectionTarget target, @Nullable List<CanonicalHistoryEntry> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        long nextSeq = resolveNextSequence(target.branchId(), target.threadId());
        for (CanonicalHistoryEntry entry : messages) {
            String mappedRole = mapViewRole(entry);
            if (mappedRole == null) {
                continue;
            }
            ConversationMessageViewEntity view = new ConversationMessageViewEntity();
            view.setId(Ids.newId(MESSAGE_VIEW_ID_PREFIX));
            view.setThreadId(target.threadId());
            view.setBranchId(target.branchId());
            view.setRunId(target.identity().runId());
            view.setSessionId(target.identity().sessionId());
            view.setCheckpointId(target.checkpointId());
            view.setSequence(nextSeq++);
            view.setRole(mappedRole);
            view.setStatus(STATUS_COMPLETED);
            List<Map<String, Object>> parts = resolveParts(entry);
            view.setParts(parts.stream().map(MessagePart::fromMap).toList());
            view.setMetadata(entry.metadata());
            view.setCreatedAt(target.now());
            view.setCompletedAt(target.now());
            messageViewMapper.insert(view);
        }
    }

    private static List<CanonicalHistoryEntry> filterHistoryEntries(@Nullable List<?> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<CanonicalHistoryEntry> entries = new ArrayList<>();
        for (Object item : raw) {
            if (item instanceof CanonicalHistoryEntry entry) {
                entries.add(entry);
            }
        }
        return entries;
    }

    private static List<CanonicalHistoryEntry> extractNewProjectedMessages(
            @Nullable Map<String, Object> before, @Nullable Map<String, Object> after) {
        if (after == null || after.isEmpty()) {
            return List.of();
        }
        Object afterRaw = after.get(CanonicalHistoryChannel.DEFAULT_NAME);
        if (!(afterRaw instanceof List<?> afterList) || afterList.isEmpty()) {
            return List.of();
        }
        Set<Long> beforeSeqs = new HashSet<>();
        Object beforeRaw = before == null ? null : before.get(CanonicalHistoryChannel.DEFAULT_NAME);
        if (beforeRaw instanceof List<?> beforeList) {
            for (Object item : beforeList) {
                if (item instanceof CanonicalHistoryEntry entry) {
                    beforeSeqs.add(entry.seq());
                }
            }
        }
        List<CanonicalHistoryEntry> added = new ArrayList<>();
        for (Object item : afterList) {
            if (item instanceof CanonicalHistoryEntry entry && !beforeSeqs.contains(entry.seq())) {
                added.add(entry);
            }
        }
        return added;
    }

    private static boolean containsAssistantMessage(List<CanonicalHistoryEntry> messages) {
        for (CanonicalHistoryEntry entry : messages) {
            if (ROLE_ASSISTANT.equals(mapViewRole(entry))) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static String extractNewFinalAnswer(
            @Nullable Map<String, Object> before, @Nullable Map<String, Object> after) {
        if (after == null) {
            return null;
        }
        Object rawAfter = after.get(BuiltInGraphIds.CONVERSATION_FINAL_ANSWER_CHANNEL);
        if (!(rawAfter instanceof String textAfter)) {
            return null;
        }
        String trimmed = textAfter.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        Object rawBefore =
                before == null
                        ? null
                        : before.get(BuiltInGraphIds.CONVERSATION_FINAL_ANSWER_CHANNEL);
        if (rawBefore instanceof String textBefore && trimmed.equals(textBefore.trim())) {
            return null;
        }
        return trimmed;
    }

    private void insertFinalAnswerMessage(ProjectionTarget target, String finalAnswer) {
        long nextSeq = resolveNextSequence(target.branchId(), target.threadId());
        ConversationMessageViewEntity view = new ConversationMessageViewEntity();
        view.setId(Ids.newId(MESSAGE_VIEW_ID_PREFIX));
        view.setThreadId(target.threadId());
        view.setBranchId(target.branchId());
        view.setRunId(target.identity().runId());
        view.setSessionId(target.identity().sessionId());
        view.setCheckpointId(target.checkpointId());
        view.setSequence(nextSeq);
        view.setRole(ROLE_ASSISTANT);
        view.setStatus(STATUS_COMPLETED);
        view.setParts(
                List.of(
                        MessagePart.fromMap(
                                Map.of("type", PART_TYPE_TEXT, PART_TYPE_TEXT, finalAnswer))));
        view.setMetadata(
                Map.of("source_channel", BuiltInGraphIds.CONVERSATION_FINAL_ANSWER_CHANNEL));
        view.setCreatedAt(target.now());
        view.setCompletedAt(target.now());
        messageViewMapper.insert(view);
    }

    private long resolveNextSequence(String branchId, String threadId) {
        long branchMax = messageViewMapper.selectMaxSequenceForBranch(branchId);
        long forkBase = 0L;
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(branchId, threadId);
        if (branch != null && branch.getForkAfterSequence() != null) {
            forkBase = branch.getForkAfterSequence();
        }
        return Math.max(branchMax, forkBase) + 1L;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> resolveParts(CanonicalHistoryEntry entry) {
        if (entry.metadata() != null
                && entry.metadata().get(METADATA_KEY_PARTS) instanceof List<?> rawParts
                && !rawParts.isEmpty()) {
            return (List<Map<String, Object>>) rawParts;
        }
        return List.of(
                Map.of(
                        "type",
                        PART_TYPE_TEXT,
                        PART_TYPE_TEXT,
                        entry.content() == null ? "" : entry.content()));
    }

    @Nullable
    private static String mapViewRole(@Nullable CanonicalHistoryEntry entry) {
        if (entry == null || entry.role() == null) {
            return null;
        }
        String role = entry.role().trim().toUpperCase(Locale.ROOT);
        if (ROLE_USER.equals(role) || ROLE_INTERACTION.equals(role)) {
            return role;
        }
        if (ROLE_ASSISTANT.equals(role)) {
            boolean hasText = entry.content() != null && !entry.content().isBlank();
            return hasText ? ROLE_ASSISTANT : null;
        }
        return null;
    }

    record ProjectionTarget(
            ExecutionIdentity identity,
            String threadId,
            String branchId,
            String checkpointId,
            Instant now) {}
}
